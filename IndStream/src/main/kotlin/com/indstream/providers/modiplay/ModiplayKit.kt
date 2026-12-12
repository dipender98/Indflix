package com.indstream.providers.modiplay

import com.indstream.Config
import com.indstream.catalog.ServerSpec
import com.indstream.shared.RawStream
import com.indstream.util.FileHostKit
import com.indstream.util.GatewayKit
import com.indstream.util.PlaybackHeaders
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.htmlLooksLikeChallenge
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The modiplay download index (`/download/{slug}-s01e08`) lists one link per file host. Each link
 * is a *download* page, so it has to be turned into that host's embed page before the player can
 * be read. Host set measured over 31 live pages.
 */
object ModiplayKit {
    const val BASE = "https://rozgarlelo.modiplay.xyz"

    private const val REFERER = "$BASE/"

    /** Download page -> embed page. Only the download shapes need a rewrite. */
    private val DOWNLOAD_TO_EMBED = listOf(
        Regex("""^https?://(?:www\.)?hanerix\.com/(?:f|d)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE) to
            "https://hanerix.com/e/%s",
        Regex("""^https?://(?:www\.)?(?:minochinos|callistanise|morencius)\.com/download/([A-Za-z0-9]+)""",
            RegexOption.IGNORE_CASE) to "https://minochinos.com/embed/%s",
    )

    /** Pages that are already playable (embed or player shell). */
    private val EMBED_PAGES = listOf(
        "hanerix.com/e/",
        "minochinos.com/embed/",
        "morencius.com/v/",
        "morencius.com/embed/",
        "vidara.to/e/",
        "bysetayico.com/e/",
        "abstream.to/e/",
        "vsembed.com/",
        "todayfiles-play.com/",
        "filesunny-play.com/",
    )

    /** Placeholder hosts (multimovies.rpmhub.site, server1.uns.bio, *.p2pplay.pro, embedseek,
     *  embed4me) only serve a "system is under maintenance" page, so they are not mapped. */
    internal fun embedUrl(link: String): String? {
        val trimmed = link.trim().trimEnd('"', '\'', ',', ';')
        if (!trimmed.startsWith("http")) return null
        // The wrapper is unwrapped separately; matching it here would add the wrapper itself.
        if (trimmed.contains("translate.google.com/website", ignoreCase = true)) return null
        for ((pattern, template) in DOWNLOAD_TO_EMBED) {
            val id = pattern.find(trimmed)?.groupValues?.get(1) ?: continue
            return template.format(id)
        }
        return trimmed.takeIf { url -> EMBED_PAGES.any { url.contains(it, ignoreCase = true) } }
    }

    internal fun collectLinks(html: String, out: MutableSet<String>) {
        val normalized = html.replace("&amp;", "&")
        val text = buildString {
            append(normalized)
            Regex("""https?://translate\.google\.com/website\?[^"']*?[?&]u=([^&"']+)""", RegexOption.IGNORE_CASE)
                .findAll(normalized)
                .forEach { match ->
                    runCatching { java.net.URLDecoder.decode(match.groupValues[1], "UTF-8") }
                        .getOrNull()
                        ?.takeIf { it.startsWith("http") }
                        ?.let { append('\n').append(it) }
                }
        }
        Regex("""https?://[^\s"'<>\\]+""").findAll(text).forEach { match ->
            embedUrl(match.value)?.let { out += it }
        }
        // proxy.php?p=streamhg&c={id} is the same link in another wrapper.
        Regex("""proxy\.php\?[^"']+""", RegexOption.IGNORE_CASE).findAll(text).forEach { match ->
            val params = match.value.substringAfter('?', "")
                .split('&')
                .mapNotNull {
                    val key = it.substringBefore('=', "").trim().lowercase()
                    val value = it.substringAfter('=', "").trim()
                    if (key.isBlank() || value.isBlank()) null else key to value
                }
                .toMap()
            val code = params["c"]?.takeIf { it.matches(Regex("""[A-Za-z0-9]+""")) } ?: return@forEach
            when (params["p"]?.lowercase()) {
                "streamhg" -> out += "https://hanerix.com/e/$code"
                "earnvids", "minochinos" -> out += "https://minochinos.com/embed/$code"
            }
        }
    }

    internal fun translateProxy(url: String): String? {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.contains('.') } ?: return null
        val proxyHost = host.replace("-", "--").replace(".", "-") + ".translate.goog"
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotBlank() } ?: "/")
            if (!uri.rawQuery.isNullOrBlank()) append('?').append(uri.rawQuery)
            append(if (uri.rawQuery.isNullOrBlank()) '?' else '&')
            append("_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en")
        }
        return "https://$proxyHost$path"
    }

    internal fun downloadPages(
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<String> {
        val cleanTitle = title.replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        val slug = cleanTitle.lowercase().replace(Regex("""[^a-z0-9]+"""), "-").trim('-')
        if (slug.isBlank()) return emptyList()
        val base = "$BASE/download/$slug"
        val releaseYear = year?.take(4)?.toIntOrNull() ?: 0
        if (type == "movie") {
            return if (releaseYear > 0) listOf(base, "$base-$releaseYear") else listOf(base)
        }
        val s = season.coerceAtLeast(1)
        val e = episode.coerceAtLeast(1)
        return listOf("$base-s%02de%02d".format(s, e))
    }

    /** Fetches every page at once and returns the embed links they list. The site is behind a
     *  Cloudflare challenge for plain requests, so a translated mirror is the fallback. */
    suspend fun collectFromPages(pages: List<String>): Set<String> {
        if (pages.isEmpty()) return emptySet()
        val links = LinkedHashSet<String>()
        val bodies = coroutineScope {
            pages.map { page -> async { fetch(page) } }.awaitAll()
        }
        bodies.forEach { body -> if (!body.isNullOrBlank()) collectLinks(body, links) }
        if (links.isEmpty()) {
            val proxied = coroutineScope {
                pages.map { page -> async { translateProxy(page)?.let { fetch(it) } } }.awaitAll()
            }
            proxied.forEach { body -> if (!body.isNullOrBlank()) collectLinks(body, links) }
        }
        return links
    }

    private suspend fun fetch(url: String): String? =
        fetchText(url, REFERER)?.takeIf { !htmlLooksLikeChallenge(it) }

    /** Reads each embed page for its packed HLS and keeps the first one that answers. */
    suspend fun resolve(spec: ServerSpec, links: Collection<String>, title: String): List<RawStream> =
        coroutineScope {
            links.map { link -> async { resolveLink(spec, link, title) } }.awaitAll().filterNotNull()
        }

    private suspend fun resolveLink(spec: ServerSpec, link: String, title: String): RawStream? {
        var body = fetch(link)
        if (body.isNullOrBlank()) body = translateProxy(link)?.let { fetch(it) }
        if (body.isNullOrBlank()) return null
        val origin = PlaybackHeaders.originOf(link) ?: return null
        val media = FileHostKit.packedHlsUrls(body, link).sortedBy { url ->
            when {
                url.contains("/hls2/", true) -> 0
                url.contains("/hls3/", true) -> 1
                url.contains("/hls4/", true) -> 2
                else -> 3
            }
        }
        if (media.isEmpty()) return null
        val headers = PlaybackHeaders.forStream(link, mapOf("Referer" to link, "Origin" to origin))
        // Sequential: the first candidate usually answers in a second, and racing them all would
        // make every miss pay the full timeout instead.
        for (url in media) {
            val probe = FileHostKit.probeHls(url, headers, timeoutSec = 5) ?: continue
            if (probe.height in 1 until Config.MIN_HEIGHT) continue
            return RawStream(
                serverId = spec.id,
                serverName = "${spec.name} ${labelOf(link)}",
                url = url,
                isM3u8 = true,
                referer = link,
                qualityHint = probe.height,
                audioLabel = probe.audioLabel,
                mediaLabel = title,
                inlineManifest = probe.master,
                extraHeaders = headers,
                verified = true,
            )
        }
        return null
    }

    internal fun labelOf(link: String): String = when {
        link.contains("hanerix", true) -> "StreamHG"
        link.contains("minochinos", true) || link.contains("callistanise", true) ||
            link.contains("morencius", true) || link.contains("earnvids", true) -> "EarnVids"
        link.contains("bysetayico", true) -> "Byse"
        else -> FileHostKit.prettyHost(FileHostKit.hostOf(link))
    }

    /** Title/year lookup result, or null when TMDB is not configured. */
    suspend fun titleYear(tmdbId: Int, type: String): Pair<String, String?>? =
        catching { GatewayKit.titleYear(tmdbId, type) }.getOrNull()
}
