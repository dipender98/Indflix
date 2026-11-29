package com.indstream

import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Tooniboy exposes a small JSON search API and one page per episode/movie.
 * Its Vidmoly mirror is the most reliable source and resolves to a direct HLS URL.
 */
object Tooniboy {
    private const val BASE = "https://tooniboy.xyz"
    private const val REFERER = "$BASE/"
    private const val CLOUDY = "https://cloudy.upns.one"

    private val EMBED = Regex("""data-src=["']((?:https?:)?//[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val IFRAME = Regex("""<iframe[^>]+src=["']((?:https?:)?//[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val VIDMOLY_SOURCE = Regex(
        """sources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+)['"]""",
        RegexOption.IGNORE_CASE,
    )
    private val MEDIA = Regex("""https?://[^"'\\\s<>]+\.(?:m3u8|mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)

    internal data class Card(val title: String, val url: String, val movie: Boolean)
    private data class Page(val text: String, val url: String)
    private data class Probe(val master: String, val height: Int, val label: String)

    suspend fun resolve(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<StreamEngine.RawStream> {
        val meta = TmdbService.fetchMeta(tmdbId, type)
            ?: throw StreamEngine.CleanMissException("no TMDB meta for $tmdbId")
        val title = meta.name?.takeIf { it.isNotBlank() }
            ?: throw StreamEngine.CleanMissException("no title for tmdb=$tmdbId")
        return resolveByTitle(spec, title, meta.year?.take(4)?.toIntOrNull(), type, season, episode)
    }

    internal suspend fun resolveByTitle(
        spec: ServerSpec,
        title: String,
        year: Int?,
        type: String,
        season: Int,
        episode: Int,
    ): List<StreamEngine.RawStream> {
        if (title.isBlank()) return emptyList()
        val movie = type == "movie"
        if (!movie && (season <= 0 || episode <= 0)) return emptyList()

        val cards = search(title)
        if (cards.isEmpty()) return emptyList()
        val card = pick(cards, title, year, movie) ?: return emptyList()
        val detailUrl = ManifestKit.resolveUrl(REFERER, card.url)
        val detail = fetchPage(detailUrl) ?: return emptyList()
        val pageUrl = if (movie) detail.url else {
            findEpisode(detail.text, detail.url, season, episode) ?: return emptyList()
        }
        val page = if (pageUrl == detail.url) detail else fetchPage(pageUrl) ?: return emptyList()
        val embeds = parseEmbeds(page.text)
        if (embeds.isEmpty()) return emptyList()

        val out = ArrayList<StreamEngine.RawStream>()
        for (embed in embeds.sortedBy(::embedPriority).take(4)) {
            val stream = when {
                embed.contains("vidmoly.", true) -> resolveVidmoly(spec, embed, title)
                embed.contains("cloudy.upns.one", true) -> resolveCloudy(spec, embed, title)
                else -> resolveGeneric(spec, embed, title)
            }
            if (stream != null) out += stream
            if (out.size >= 2) break
        }
        return out.distinctBy { it.url }
    }

    private suspend fun search(title: String): List<Card> = parseSearch(fetchSearchJson(title))

    private suspend fun fetchSearchJson(title: String): String? {
        val query = URLEncoder.encode(title, "UTF-8")
        return fetchText("$BASE/search/all?q=$query", REFERER, 10, jsonHeaders())
    }

    internal fun parseSearch(body: String?): List<Card> {
        if (body.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<Card>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val url = item.optString("url").trim()
            val name = item.optString("title").trim()
            if (url.isBlank() || name.isBlank()) continue
            out += Card(name, url, item.optString("type").equals("movie", true))
        }
        return out
    }

    internal fun pick(cards: List<Card>, title: String, year: Int?, movie: Boolean): Card? =
        cards.asSequence()
            .filter { it.movie == movie }
            .filter { TitleMatch.yearMatches(year, TitleMatch.parseYear(it.title)) }
            .map { it to TitleMatch.titleDistance(title, it.title) }
            .filter { (_, score) -> score >= 0.62 }
            .maxByOrNull { it.second }
            ?.first

    private suspend fun findEpisode(detail: String, detailUrl: String, season: Int, episode: Int): String? {
        val found = StreamEngine.findAnimeEpisode(detail, season, episode) { number ->
            fetchPage("${detailUrl.trimEnd('/')}/season/$number", htmlHeaders(detailUrl))?.text
        } ?: return null
        return ManifestKit.resolveUrl(detailUrl, found)
    }

    internal fun parseEmbeds(html: String): List<String> {
        val text = html.replace("\\/", "/").replace("\\\"", "\"")
        return (EMBED.findAll(text).map { it.groupValues[1] } +
            IFRAME.findAll(text).map { it.groupValues[1] })
            .map { it.trim() }
            .map { if (it.startsWith("//")) "https:$it" else it }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()
    }

    internal fun embedPriority(url: String): Int = when {
        url.contains("vidmoly.", true) -> 0
        url.contains("cloudy.upns.one", true) -> 1
        url.contains("filesforever.", true) -> 2
        else -> 3
    }

    private suspend fun resolveVidmoly(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): StreamEngine.RawStream? {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return null
        val source = VIDMOLY_SOURCE.find(page.text)?.groupValues?.get(1)
            ?: MEDIA.find(page.text)?.value
            ?: return null
        val masterUrl = source.replace("\\/", "/").trim()
        if (!masterUrl.startsWith("http")) return null
        val origin = PlaybackHeaders.originOf(page.url) ?: return null
        val headers = PlaybackHeaders.forStream(
            page.url,
            mapOf("Referer" to page.url, "Origin" to origin),
        )
        val probe = probeHls(masterUrl, headers) ?: return null
        return StreamEngine.RawStream(
            serverId = spec.id,
            serverName = "${spec.name} Vidmoly",
            url = masterUrl,
            isM3u8 = true,
            referer = page.url,
            qualityHint = probe.height,
            audioLabel = probe.label,
            mediaLabel = title,
            inlineManifest = probe.master,
            extraHeaders = headers,
            verified = true,
            requiresBridge = true,
        )
    }

    private suspend fun resolveCloudy(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): StreamEngine.RawStream? {
        val token = embed.substringAfter('#', "").trim()
        if (token.isBlank()) return null
        val api = "$CLOUDY/api/public/resolve?file1=${URLEncoder.encode(token, "UTF-8")}"
        val body = fetchText(api, REFERER, 8, jsonHeaders()) ?: return null
        val url = runCatching { JSONObject(body).optString("url") }.getOrNull()
            ?.takeIf { it.startsWith("http") } ?: return null
        return streamFromDirect(spec, "$CLOUDY/", url, title, "Cloudy")
    }

    private suspend fun resolveGeneric(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): StreamEngine.RawStream? {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return null
        val url = MEDIA.find(page.text.replace("\\/", "/"))?.value ?: return null
        val origin = PlaybackHeaders.originOf(page.url) ?: return null
        return streamFromDirect(spec, page.url, url, title, "Embed", origin)
    }

    private suspend fun streamFromDirect(
        spec: ServerSpec,
        referer: String,
        url: String,
        title: String,
        label: String,
        origin: String = PlaybackHeaders.originOf(referer).orEmpty(),
    ): StreamEngine.RawStream? {
        val headers = PlaybackHeaders.forStream(
            referer,
            mapOf("Referer" to referer, "Origin" to origin),
        )
        val hls = url.contains(".m3u8", true)
        val probe = if (hls) probeHls(url, headers) else probeDirect(url, headers)
        if (probe == null && hls) return null
        return StreamEngine.RawStream(
            serverId = spec.id,
            serverName = "${spec.name} $label",
            url = url,
            isM3u8 = hls,
            referer = referer,
            qualityHint = probe?.height ?: 0,
            audioLabel = probe?.label.orEmpty(),
            mediaLabel = title,
            inlineManifest = probe?.master,
            extraHeaders = headers,
            verified = probe != null,
            requiresBridge = hls,
        )
    }

    private suspend fun probeHls(url: String, headers: Map<String, String>): Probe? {
        val master = fetchMediaText(url, headers, 6) ?: return null
        if (!master.contains("#EXTM3U", true)) return null
        val first = master.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return null
        val childUrl = ManifestKit.resolveUrl(url, first)
        val segment = if (master.contains("#EXT-X-STREAM-INF", true)) {
            val child = fetchMediaText(childUrl, headers, 6) ?: return null
            val line = child.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return null
            ManifestKit.resolveUrl(childUrl, line)
        } else childUrl
        if (!probeSegment(segment, headers)) return null
        return Probe(master, ManifestKit.bestHeightOf(master, url), StreamEngine.manifestAudioLabel(master))
    }

    private suspend fun probeDirect(url: String, headers: Map<String, String>): Probe? {
        if (!probeSegment(url, headers)) return null
        return Probe("", LinkNaming.qualityHeight(url, ""), "")
    }

    private suspend fun probeSegment(url: String, headers: Map<String, String>): Boolean =
        probeSegmentOnce(url, headers) || probeSegmentOnce(url, withoutPlaybackHeaders(headers))

    private suspend fun probeSegmentOnce(url: String, headers: Map<String, String>): Boolean {
        val response = withTimeoutOrNull(4_000L) {
            runCatching {
                app.get(
                    url,
                    timeout = 4,
                    headers = headers + mapOf("Range" to "bytes=0-1023", "Accept-Encoding" to "identity"),
                )
            }.getOrNull()
        } ?: return false
        val type = response.headers["Content-Type"].orEmpty().lowercase()
        return response.code in 200..299 &&
            !type.startsWith("image/") &&
            !type.contains("text/html") &&
            !type.contains("json")
    }

    private suspend fun fetchPage(url: String, headers: Map<String, String> = htmlHeaders(REFERER)): Page? =
        fetchPageOnce(url, headers) ?: fetchPageOnce(url, withoutPlaybackHeaders(headers))

    private suspend fun fetchPageOnce(url: String, headers: Map<String, String>): Page? =
        withTimeoutOrNull(12_000L) {
            runCatching {
                val response = app.get(url, timeout = 12, headers = headers)
                val text = response.text
                if (response.isSuccessful && text.isNotBlank()) Page(text, response.url) else null
            }.getOrNull()
        }

    private suspend fun fetchMediaText(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): String? = fetchMediaTextOnce(url, headers, timeoutSec)
        ?: fetchMediaTextOnce(url, withoutPlaybackHeaders(headers), timeoutSec)

    private suspend fun fetchMediaTextOnce(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): String? = withTimeoutOrNull(timeoutSec * 1000L) {
        runCatching { app.get(url, timeout = timeoutSec, headers = headers).text }.getOrNull()
    }

    private fun withoutPlaybackHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !it.equals("Referer", true) && !it.equals("Origin", true) }

    private suspend fun fetchText(
        url: String,
        referer: String,
        timeoutSec: Long,
        headers: Map<String, String>,
    ): String? = withTimeoutOrNull(timeoutSec * 1000L) {
        runCatching { app.get(url, timeout = timeoutSec, headers = headers + ("Referer" to referer)).text }
            .getOrNull()
    }

    private fun htmlHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to HttpKit.userAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Referer" to referer,
    )

    private fun jsonHeaders(): Map<String, String> = mapOf(
        "User-Agent" to HttpKit.userAgent,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to REFERER,
    )
}
