package com.indstream.providers.toonix

import com.indstream.Config

import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

import com.indstream.shared.CleanMissException
import com.indstream.util.HttpKit
import com.indstream.shared.RawStream
import com.indstream.catalog.SearchRank
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TmdbService

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object ToonixResolver : ProviderResolver {

    override val id = "toonix"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "toonix payload"
    override val missMessage = "toonix returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val title = TmdbService.fetchMeta(ctx.tmdbId, ctx.type)?.name
            ?: throw CleanMissException("no title for tmdb=${ctx.tmdbId} (title-keyed API)")
        return resolveFor(ctx.spec, title, ctx.type, ctx.season, ctx.episode)
    }

    private const val BASE = "https://toonix.bond"
    private const val REFERER = "$BASE/"

    private data class Card(val href: String, val title: String, val movie: Boolean)

    private suspend fun resolveFor(
        spec: ServerSpec,
        title: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        if (title.isBlank()) return emptyList()
        val html = fetch("$BASE/search?q=${URLEncoder.encode(title, "UTF-8")}") ?: return emptyList()
        val cards = parseSearch(html)
        if (cards.isEmpty()) return emptyList()

        val wantedMovie = type == "movie"
        val wanted = SearchRank.normalizeTitle(title)
        val hit = cards.asSequence()
            .filter { it.movie == wantedMovie }
            .maxByOrNull { score(wanted, SearchRank.normalizeTitle(it.title)) }
            ?.takeIf { score(wanted, SearchRank.normalizeTitle(it.title)) >= 0.55 }
            ?: cards.asSequence()
                .maxByOrNull { score(wanted, SearchRank.normalizeTitle(it.title)) }
                ?.takeIf { score(wanted, SearchRank.normalizeTitle(it.title)) >= 0.7 }
            ?: return emptyList()

        val path = hit.href.removePrefix(BASE).trimEnd('/')
        val pageUrl = if (wantedMovie) "$BASE/watch/${path.substringAfterLast('/')}"
        else "$BASE$path/$season/$episode"
        val page = fetch(pageUrl) ?: return emptyList()
        return extract(spec, page, title)
    }

    private suspend fun fetch(url: String): String? = runCatching {
        val response = app.get(url, headers = mapOf("User-Agent" to HttpKit.userAgent, "Referer" to REFERER))
        response.text.takeIf { response.isSuccessful && it.isNotBlank() }
    }.getOrNull()

    private fun parseSearch(html: String): List<Card> {
        val doc = Jsoup.parse(html, REFERER)
        val out = LinkedHashMap<String, Card>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }.trim()
            if (!href.startsWith("$BASE/show/") && !href.startsWith("$BASE/title/")) continue
            val title = anchor.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: anchor.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            out.putIfAbsent(href, Card(href, title, href.contains("/title/")))
        }
        return out.values.toList()
    }

    private suspend fun extract(spec: ServerSpec, html: String, title: String): List<RawStream> {
        val out = LinkedHashMap<String, RawStream>()
        val flight = html.replace("\\\"", "\"")

        fun add(url: String, audio: String = "", quality: Int = 0) {
            val clean = url.trim()
            if (!clean.startsWith("http") || out.containsKey(clean)) return
            if (quality in 1 until Config.MIN_HEIGHT) return
            val hls = clean.contains(".m3u8", true) || clean.contains("/api/stream/")
            val dash = clean.contains(".mpd", true)
            out[clean] = RawStream(
                serverId = spec.id,
                serverName = spec.name,
                url = clean,
                isM3u8 = hls || dash,
                referer = REFERER,
                qualityHint = quality,
                audioLabel = audio,
                mediaLabel = title,
                isDash = dash,
                extraHeaders = mapOf(
                    "User-Agent" to HttpKit.userAgent,
                    "Referer" to REFERER,
                    "Origin" to REFERER.trimEnd('/'),
                ),
                requiresBridge = true,
            )
        }

        Regex(""""legacySrc":"([^"]+)"""").find(flight)?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") }
            ?.let { add(it) }

        val serversAt = flight.indexOf("\"servers\":[")
        if (serversAt >= 0) {
            val raw = jsonArrayAfter(flight, serversAt + "\"servers\":".length)
            val servers = raw?.let { runCatching { JSONArray(it) }.getOrNull() }
            servers?.let {
                for (index in 0 until it.length()) {
                    val server = it.optJSONObject(index) ?: continue
                    val key = server.optString("key")
                    val src = server.optString("src").trim()
                    if (src.contains("/api/hydrax/")) {
                        for ((url, label) in resolveHydrax(src)) {
                            val playable = if (url.contains("&filename=")) url else "$url&filename=video.mp4"
                            add(playable, if (key == "ad-hx") "Server 2" else key, label.removeSuffix("p").toIntOrNull() ?: 0)
                        }
                        continue
                    }
                    if (src.startsWith("/") || src.startsWith("http")) {
                        val url = if (src.startsWith("http")) src else BASE + src
                        add(url, if (key == "ra") "Server 1" else key)
                    }
                    val versions = server.optJSONArray("versions") ?: continue
                    for (v in 0 until versions.length()) {
                        val version = versions.optJSONObject(v) ?: continue
                        val versionSrc = version.optString("src").trim()
                        if (versionSrc.isBlank()) continue
                        val url = if (versionSrc.startsWith("http")) versionSrc else BASE + versionSrc
                        val label = version.optString("label").ifBlank { key }
                        add(url, listOf(if (key == "ra") "Server 1" else key, label).filter { it.isNotBlank() }.joinToString(" · "))
                    }
                }
            }
        }

        if (out.isEmpty()) {
            Regex("""https?://[^"\\\s]+\.(?:m3u8|mp4)[^"\\\s]*""").findAll(flight)
                .map { it.value }
                .distinct()
                .take(6)
                .forEach { add(it) }
        }
        return out.values.toList()
    }

    private suspend fun resolveHydrax(src: String): List<Pair<String, String>> {
        val url = if (src.startsWith("http")) src else BASE + src
        val body = fetch(url) ?: return emptyList()
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val qualities = root.optJSONArray("qualities") ?: return emptyList()
        return (0 until qualities.length()).mapNotNull { index ->
            val item = qualities.optJSONObject(index) ?: return@mapNotNull null
            val link = item.optString("src").trim().takeIf { it.startsWith("http") } ?: return@mapNotNull null
            link to item.optString("label")
        }
    }

    private fun jsonArrayAfter(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until text.length) {
            val c = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return text.substring(start, index + 1)
                    }
                }
            }
        }
        return null
    }

    private fun score(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        if (a.length >= 4 && (b.startsWith(a) || a.startsWith(b))) return 0.9
        val shared = a.split(' ').filter { it.length >= 2 }.count { it in b }
        return shared.toDouble() / maxOf(1, a.split(' ').size)
    }
}
