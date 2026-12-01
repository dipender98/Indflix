package com.indstream.resolvers

import com.indstream.HttpKit
import com.indstream.ManifestKit
import com.indstream.PlaybackHeaders
import com.indstream.RawStream
import com.indstream.ServerFarm
import com.indstream.kit.catching
import com.indstream.kit.htmlLooksLikeChallenge
import com.indstream.kit.okHeaders
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import kotlinx.coroutines.withTimeoutOrNull

object CineverseResolver : ProviderResolver {

    override val id = "cineverse"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "cineverse/modiplay"
    override val missMessage = "cineverse returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val page = if (type == "movie") ServerFarm.buildMovieUrl(spec, tmdbId.toString())
        else ServerFarm.buildTvUrl(spec, tmdbId.toString(), season, episode)
        val html = cineverseFetch(page, spec.referer) ?: return emptyList()
        val out = LinkedHashSet<String>()
        CINEVERSE_IFRAME.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { frame ->
            val frameUrl = ManifestKit.resolveUrl(page, frame)
            cineverseFetch(frameUrl, page)?.let { proxyHtml ->
                out += parseCineverseProxy(proxyHtml)
            }
        }
        out += parseCineverseStreams(html, page)
        val headers = mapOf(
            "User-Agent" to HttpKit.userAgent,
            "Referer" to page,
            "Origin" to (PlaybackHeaders.originOf(page) ?: spec.referer ?: page),
        )
        return out.mapNotNull { url ->
            val clean = url.trim()
            if (!isCineverseMedia(clean)) return@mapNotNull null
            RawStream(
                serverId = spec.id,
                serverName = spec.name,
                url = clean,
                isM3u8 = clean.contains(".m3u8", true),
                isDash = clean.contains(".mpd", true),
                referer = page,
                qualityHint = ManifestKit.resolutionFromUrl(clean),
                extraHeaders = headers,
                requiresBridge = false,
            )
        }.distinctBy { it.url }.take(6)
    }

    @Volatile private var cineverseCf: CloudflareKiller? = null

    private fun cineverseCfKiller(): CloudflareKiller =
        cineverseCf ?: CloudflareKiller().also { cineverseCf = it }

    private suspend fun cineverseFetch(url: String, referer: String?): String? {
        val headers = okHeaders(referer)
        val first = withTimeoutOrNull(8_000L) {
            catching { app.get(url, timeout = 8, headers = headers).text }.getOrNull()
        }
        if (!first.isNullOrBlank() && !htmlLooksLikeChallenge(first)) return first
        return withTimeoutOrNull(20_000L) {
            catching {
                app.get(url, timeout = 20, headers = headers, interceptor = cineverseCfKiller()).text
            }.getOrNull()
        }?.takeIf { !htmlLooksLikeChallenge(it) }
    }

    private val CINEVERSE_IFRAME = Regex(
        """<iframe[^>]+src=["']([^"']*proxy\.php[^"']*)""",
        RegexOption.IGNORE_CASE,
    )

    private val CINEVERSE_MEDIA = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mpd)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private val CINEVERSE_DIRECT = Regex(
        """(?:directSrc\s*[:=]|["']src["']\s*:)\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )

    private fun isCineverseMedia(value: String): Boolean {
        val lower = value.lowercase()
        return lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".mpd")
    }

    internal fun parseCineverseStreams(html: String, base: String): List<String> {
        if (html.isBlank()) return emptyList()
        val clean = html.replace("\\/", "/").replace("&amp;", "&")
        val out = LinkedHashSet<String>()
        CINEVERSE_DIRECT.findAll(clean).forEach { match ->
            val value = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (value.isNotBlank()) out += ManifestKit.resolveUrl(base, value)
        }
        CINEVERSE_MEDIA.findAll(clean).forEach { out += it.value }
        return out.filter { isCineverseMedia(it) }.distinct()
    }

    internal fun parseCineverseProxy(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val clean = html.replace("\\/", "/").replace("&amp;", "&")
        val out = LinkedHashSet<String>()
        Regex("""[?&]url=([^"'&\s]+)""", RegexOption.IGNORE_CASE).findAll(clean).forEach { match ->
            runCatching { java.net.URLDecoder.decode(match.groupValues[1], "UTF-8") }
                .getOrNull()?.takeIf { isCineverseMedia(it) }?.let { out += it }
        }
        CINEVERSE_MEDIA.findAll(clean).forEach { out += it.value }
        return out.filter { isCineverseMedia(it) }.distinct()
    }
}
