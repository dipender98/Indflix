package com.indstream.providers.hdhub4u

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.util.GatewayKit
import com.indstream.util.fetchText
import com.indstream.util.relUrl
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import org.jsoup.Jsoup

object HDHub4uResolver : ProviderResolver {
    override val id = "hdhub4u"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "rotator archive files"
    override val missMessage = "rotator archive returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val (title, year) = GatewayKit.titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val base = Domains.base("hdhub4u") ?: "https://new8.hdhub4u.cl"
        val search = fetchText("$base/search/${enc(title).replace("+", "%20")}/", base)
            ?: throw CleanMissException("no search answer")
        val posts = GatewayKit.rankedHits(GatewayKit.ariaHits(search, base), title, year)
        if (posts.isEmpty()) throw CleanMissException("no match")
        val out = mutableListOf<RawStream>()
        for (postUrl in posts) {
            val post = fetchText(postUrl, base) ?: continue
            if (!GatewayKit.hubPostYearOk(post, year)) continue
            val anchors = Jsoup.parse(post, postUrl).select("a[href]").mapNotNull { a ->
                val href = a.attr("abs:href").trim()
                if (!GatewayKit.HUB_GATEWAY_HOST_ALT.containsMatchIn(href)) {
                    return@mapNotNull null
                }
                href to a.text().trim()
            }.filter { !it.second.contains("watch", ignoreCase = true) }.distinctBy { it.first }
            val links = GatewayKit.episodeOrSeason(anchors, { "${it.second} ${it.first}" }, type, season, episode)
                .sortedByDescending { GatewayKit.releaseHeightOf(it.second) }
                .take(8)
            val language = GatewayKit.releaseLanguageOf(post)
            for ((href, label) in links) {
                val hosts = if (href.contains("greenmotors", ignoreCase = true)) {
                    val gateway = fetchText(href, postUrl) ?: continue
                    val archive = GatewayKit.rotatorTarget(gateway)
                        ?: GatewayKit.jsRedirectTarget(gateway)?.let { relUrl(href, it) }
                        ?: continue
                    val archivePage = fetchText(archive, href) ?: continue
                    GatewayKit.fileHostLinks(archivePage, archive)
                } else {
                    listOf(href to label)
                }
                out += GatewayKit.hostStreams(
                    spec, hosts, label, postUrl,
                    GatewayKit.releaseLanguageOf(label).ifBlank { language }, GatewayKit.normalizeSizeToken(label),
                )
            }
            if (out.isNotEmpty()) return out.distinctBy { it.url }
        }
        throw CleanMissException("no file links")
    }
}
