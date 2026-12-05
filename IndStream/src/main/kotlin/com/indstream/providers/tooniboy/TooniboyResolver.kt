package com.indstream.providers.tooniboy

import com.indstream.Config
import com.indstream.util.AnimeKit
import com.indstream.util.manifestAudioLabel
import android.util.Log
import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

import com.indstream.providers.abyss.AbyssProxy
import com.indstream.util.Base64Kit
import com.indstream.shared.CleanMissException
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.util.ManifestKit
import com.indstream.util.PlaybackHeaders
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.catalog.TmdbService
import com.indstream.util.FileHostKit
import com.indstream.util.HostMedia
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object TooniboyResolver : ProviderResolver {

    override val id = "tooniboy"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "toonstream mirrors hls"
    override val missMessage = "toonstream returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        resolveFor(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)

    private const val BASE = "https://tooniboy.xyz"
    private const val REFERER = "$BASE/"
    private const val CLOUDY = "https://cloudy.upns.one"

    private val EMBED = Regex(
        """(?:data-src|data-lazy-src|data-url|data-player|data-embed|data-video)=["']((?:https?:)?//[^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val IFRAME = Regex("""<iframe[^>]+src=["']((?:https?:)?//[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val VIDMOLY_SOURCE = Regex(
        """sources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+)['"]""",
        RegexOption.IGNORE_CASE,
    )
    private val MEDIA = Regex("""https?://[^"'\\\s<>]+\.(?:m3u8|mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
    private val FILESFOREVER_SLUG = Regex("""filesforever\.[a-z]+/(?:embed|file)/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
    private val NON_STREAM_EMBED = Regex("""youtube\.|youtu\.be|about:blank""", RegexOption.IGNORE_CASE)
    private val GDM_SID = Regex("""id="gdmrfid"\s+value="([^"]+)"""")

    internal data class Card(val title: String, val url: String, val movie: Boolean)
    internal data class Mirror(val name: String, val url: String)
    private data class Page(val text: String, val url: String)
    private data class Probe(val master: String, val height: Int, val label: String)

    private suspend fun resolveFor(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val meta = TmdbService.fetchMeta(tmdbId, type)
            ?: throw CleanMissException("no TMDB meta for $tmdbId")
        val title = meta.name?.takeIf { it.isNotBlank() }
            ?: throw CleanMissException("no title for tmdb=$tmdbId")
        return resolveByTitle(spec, title, meta.year?.take(4)?.toIntOrNull(), type, season, episode)
    }

    internal suspend fun resolveByTitle(
        spec: ServerSpec,
        title: String,
        year: Int?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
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

        val deadline = System.currentTimeMillis() + 42_000L
        val resolved = coroutineScope {
            val gate = Semaphore(8)
            embeds.map { it to embedPriority(it) }
                .sortedBy { it.second }
                .map { (embed, priority) ->
                    async {
                        gate.withPermit {
                            if (System.currentTimeMillis() >= deadline) return@withPermit emptyList()
                            val timeout = when {
                                priority >= 6 -> 8_000L
                                priority <= 2 -> 30_000L
                                priority == 4 -> 30_000L
                                else -> 20_000L
                            }
                            withTimeoutOrNull(timeout) {
                                try {
                                    resolveEmbed(spec, embed, title)
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Exception) {
                                    Log.w("IndStream", "mirror resolve failed: ${e.message}")
                                    emptyList()
                                }
                            }.orEmpty()
                        }
                    }
                }.awaitAll()
        }
        return resolved.flatten().filter(::isAtLeast720p).distinctBy { it.url }
    }

    private suspend fun resolveEmbed(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> = when {
        embed.contains("vidmoly.", true) -> listOfNotNull(resolveVidmoly(spec, embed, title))
        embed.contains("cloudy.upns.", true) || embed.contains("vidc.upns.", true) ->
            listOfNotNull(resolveCloudy(spec, embed, title))
        embed.contains("vidara.", true) -> listOfNotNull(resolveVidara(spec, embed, title))
        embed.contains("abyssplayer.", true) || embed.contains("abyss.to", true) ->
            resolveAbyss(spec, embed, title)
        embed.contains("ravok.", true) -> listOfNotNull(resolveRavok(spec, embed, title))
        embed.contains("rubystm.", true) || embed.contains("nuvorel.", true) ->
            resolveRuby(spec, embed, title)
        embed.contains("blakiteapi.", true) -> resolveBlakite(spec, embed, title)
        embed.contains("mixdrop.", true) -> resolveMixdrop(spec, embed, title)
        embed.contains("dood.", true) || embed.contains("playmogo.", true) ->
            resolveDood(spec, embed, title)
        embed.contains("lulustream.", true) || embed.contains("lplaygo.", true) ||
            embed.contains("streamhide.", true) -> resolvePacked(spec, embed, title)
        else -> {
            val slug = filesforeverSlug(embed)
            if (slug != null) resolveFilesforever(spec, slug, title)
            else listOfNotNull(resolveGeneric(spec, embed, title))
        }
    }

    internal fun filesforeverSlug(url: String): String? =
        FILESFOREVER_SLUG.find(url)?.groupValues?.get(1)

    internal fun vidaraCode(url: String): String? {
        if (!url.contains("vidara.", ignoreCase = true)) return null
        return url.substringAfterLast('/').substringBefore('?').trim()
            .takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
    }

    private fun isAtLeast720p(stream: RawStream): Boolean =
        stream.qualityHint == 0 || stream.qualityHint >= Config.MIN_HEIGHT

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
        val found = AnimeKit.findAnimeEpisode(detail, season, episode) { number ->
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
            .filterNot { NON_STREAM_EMBED.containsMatchIn(it) }
            .distinct()
            .toList()
    }

    internal fun embedPriority(url: String): Int = when {
        url.contains("vidmoly.", true) -> 0
        url.contains("cloudy.upns.", true) || url.contains("vidc.upns.", true) -> 1
        filesforeverSlug(url) != null -> 2
        url.contains("vidara.", true) -> 3
        url.contains("abyssplayer.", true) || url.contains("abyss.to", true) -> 4
        url.contains("ravok.", true) -> 5
        url.contains("rubystm.", true) || url.contains("nuvorel.", true) -> 6
        url.contains("blakiteapi.", true) -> 7
        url.contains("lulustream.", true) || url.contains("lplaygo.", true) -> 8
        url.contains("mixdrop.", true) -> 9
        url.contains("dood.", true) || url.contains("playmogo.", true) -> 10
        else -> 11
    }

    private suspend fun resolveVidmoly(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): RawStream? {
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
        if (probe.height in 1 until Config.MIN_HEIGHT) return null
        return RawStream(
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
        )
    }

    private suspend fun resolveCloudy(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): RawStream? {
        val token = embed.substringAfter('#', "").trim()
        if (token.isBlank()) return null
        val origin = PlaybackHeaders.originOf(embed) ?: CLOUDY
        val api = "$origin/api/public/resolve?file1=${URLEncoder.encode(token, "UTF-8")}"
        val body = fetchText(api, REFERER, 8, jsonHeaders()) ?: return null
        val url = runCatching { JSONObject(body).optString("url") }.getOrNull()
            ?.takeIf { it.startsWith("http") } ?: return null
        return streamFromDirect(spec, "$origin/", url, title, "Cloudy")
    }

    private suspend fun resolveVidara(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): RawStream? {
        val code = vidaraCode(embed) ?: return null
        val origin = PlaybackHeaders.originOf(embed) ?: return null
        val response = withTimeoutOrNull(12_000L) {
            runCatching {
                app.post(
                    "$origin/api/stream",
                    timeout = 12,
                    headers = jsonHeaders() + ("Referer" to "$origin/"),
                    json = mapOf("filecode" to code, "device" to "web"),
                )
            }.getOrNull()
        } ?: return null
        if (!response.isSuccessful) return null
        val masterUrl = runCatching {
            JSONObject(response.text).optString("streaming_url").trim()
        }.getOrNull()?.takeIf { it.startsWith("http") } ?: return null
        val headers = PlaybackHeaders.forStream(
            "$origin/",
            mapOf("Referer" to "$origin/", "Origin" to origin),
        )
        val probe = probeHls(masterUrl, headers) ?: return null
        if (probe.height in 1 until Config.MIN_HEIGHT) return null
        return RawStream(
            serverId = spec.id,
            serverName = "${spec.name} Vidara",
            url = masterUrl,
            isM3u8 = true,
            referer = "$origin/",
            qualityHint = probe.height,
            audioLabel = probe.label,
            mediaLabel = title,
            inlineManifest = probe.master,
            extraHeaders = headers,
            verified = true,
        )
    }

    private suspend fun resolveAbyss(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> =
        AbyssProxy.resolveAll(embed).map { resolved ->
            RawStream(
                serverId = spec.id,
                serverName = "${spec.name} Abyss",
                url = resolved.url,
                isM3u8 = false,
                qualityHint = resolved.height,
                audioLabel = resolved.audioLabel,
                mediaLabel = title,
                verified = true,
            )
        }

    private suspend fun resolveRavok(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): RawStream? {
        val code = embed.substringAfter("/video/", "").substringBefore('?').trim()
            .takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) } ?: return null
        val origin = PlaybackHeaders.originOf(embed) ?: return null
        val masterUrl = AnimeKit.resolvePlayerApi(origin, code, "$origin/") ?: return null
        return streamFromDirect(spec, "$origin/", masterUrl, title, "Ravok", origin)
    }

    private suspend fun resolveFilesforever(
        spec: ServerSpec,
        slug: String,
        title: String,
    ): List<RawStream> {
        val page = fetchPage(
            "https://filesforever.link/embed/$slug",
            htmlHeaders(REFERER) + ("Origin" to "https://filesforever.link"),
        ) ?: return emptyList()
        val sid = GDM_SID.find(page.text)?.groupValues?.get(1) ?: slug
        val origin = PlaybackHeaders.originOf(page.url) ?: return emptyList()
        val helper = fetchPost(
            "$origin/embedhelper2.php",
            "$origin/",
            10,
            mapOf(
                "sid" to sid,
                "UserFavSite" to "",
                "currentDomain" to origin.substringAfter("://"),
            ),
        ) ?: return emptyList()
        val mirrors = parseMirrors(helper)
        if (mirrors.isEmpty()) return emptyList()
        return coroutineScope {
            val gate = Semaphore(6)
            mirrors.sortedBy { mirrorPriority(it.url) }.map { mirror ->
                async {
                    gate.withPermit {
                        withTimeoutOrNull(12_000L) {
                            runCatching { resolveMirror(spec, mirror, title) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                }
            }.awaitAll().flatten()
        }.distinctBy { it.url }
    }

    private fun mirrorPriority(url: String): Int = when {
        url.contains("hanerix.", true) -> 0
        url.contains("bysetayico.", true) -> 1
        url.contains("morencius.", true) -> 2
        url.contains("voe.", true) -> 3
        url.contains("mixdrop.", true) -> 4
        url.contains("dood.", true) -> 5
        url.contains("lplaygo.", true) || url.contains("lulustream.", true) -> 6
        else -> 7
    }

    internal fun parseMirrors(body: String): List<Mirror> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val sources = root.optJSONObject("sources") ?: return emptyList()
        val mresult = runCatching {
            JSONObject(String(Base64Kit.decode(root.optString("mresult")), Charsets.UTF_8))
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<Mirror>(sources.length())
        val keys = sources.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = sources.optJSONObject(key) ?: continue
            val code = mresult.optString(key).trim().takeIf { it.isNotEmpty() } ?: continue
            val base = entry.optString("siteUrl").trim().takeIf { it.startsWith("http") } ?: continue
            val name = entry.optString("friendlyName").ifBlank { key }
            out += Mirror(FileHostKit.prettyHost(name), base + code)
        }
        return out
    }

    private suspend fun resolveMirror(
        spec: ServerSpec,
        mirror: Mirror,
        title: String,
    ): List<RawStream> {
        val pageUrl = mirror.url
        val host = FileHostKit.hostOf(pageUrl)
        val origin = PlaybackHeaders.originOf(pageUrl) ?: return emptyList()
        val referer = pageUrl
        val headers = htmlHeaders(referer) + ("Origin" to origin)
        if (host.contains("byse")) {
            val code = pageUrl.substringAfterLast('/').substringBefore('?').substringBefore('#')
            val api = fetchText("$origin/api/videos/$code", referer, 10, headers) ?: return emptyList()
            val media = FileHostKit.byseMedia(api) ?: return emptyList()
            return media.mapNotNull { mediaStream(spec, mirror, it, referer, origin, title) }
        }
        val page = fetchPage(pageUrl, headers) ?: return emptyList()
        if (page.text.contains("File is no longer available", true) ||
            page.text.contains("File expired", true)
        ) {
            return emptyList()
        }
        val media = when {
            host.contains("mixdrop") -> listOfNotNull(
                FileHostKit.mixdropUrl(page.text)?.let { HostMedia(it, false) },
            )
            host.contains("dood") -> FileHostKit.doodMedia(page.text, page.url, headers)
            else -> FileHostKit.packedHlsUrls(page.text, page.url).map { HostMedia(it, true) }
                .ifEmpty {
                    MEDIA.findAll(page.text.replace("\\/", "/"))
                        .map { HostMedia(it.value, it.value.contains(".m3u8", true)) }
                        .toList()
                }
        }
        return media.mapNotNull { mediaStream(spec, mirror, it, referer, origin, title) }
    }

    private suspend fun mediaStream(
        spec: ServerSpec,
        mirror: Mirror,
        media: HostMedia,
        referer: String,
        origin: String,
        title: String,
    ): RawStream? {
        val headers = PlaybackHeaders.forStream(
            referer,
            mapOf("Referer" to referer, "Origin" to origin),
        )
        val probe = if (media.isM3u8) probeHls(media.url, headers)
        else probeDirect(media.url, headers)
        if (media.isM3u8 && probe == null) return null
        val height = probe?.height?.takeIf { it > 0 } ?: media.height
        if (height in 1 until Config.MIN_HEIGHT) return null
        return RawStream(
            serverId = spec.id,
            serverName = "${spec.name} ${mirror.name}",
            url = media.url,
            isM3u8 = media.isM3u8,
            referer = referer,
            qualityHint = height,
            audioLabel = probe?.label.orEmpty(),
            mediaLabel = title,
            inlineManifest = probe?.master?.takeIf { it.isNotBlank() },
            extraHeaders = headers,
            verified = probe != null,
        )
    }

    private suspend fun fetchPost(
        url: String,
        referer: String,
        timeoutSec: Long,
        fields: Map<String, String>,
    ): String? = withTimeoutOrNull(timeoutSec * 1000L) {
        runCatching {
            val body = fields.entries.joinToString("&") { (key, value) ->
                "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
            }.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType())
            val headers = jsonHeaders() + ("Referer" to referer) +
                (PlaybackHeaders.originOf(url)?.let { mapOf("Origin" to it) } ?: emptyMap())
            app.post(
                url,
                timeout = timeoutSec,
                headers = headers,
                requestBody = body,
            ).text
        }.getOrNull()
    }

    private suspend fun resolveRuby(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return emptyList()
        val code = Regex("""/e/([A-Za-z0-9]{12})""").find(embed)?.groupValues?.get(1)
            ?: Regex("""file_code["']?\s*(?:value=)?["']([A-Za-z0-9]{12})""")
                .find(page.text)?.groupValues?.get(1)
            ?: return emptyList()
        val origin = PlaybackHeaders.originOf(page.url) ?: return emptyList()
        val referer = page.url
        val body = fetchPost(
            "$origin/dl",
            referer,
            12,
            mapOf(
                "op" to "embed",
                "file_code" to code,
                "auto" to "1",
                "referer" to REFERER,
            ),
        ) ?: return emptyList()
        val master = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(body)?.groupValues?.get(1)
            ?: Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']""")
                .find(body)?.groupValues?.get(1)
            ?: return emptyList()
        return listOfNotNull(
            mediaStream(
                spec,
                Mirror("Ruby", embed),
                HostMedia(master, true),
                referer,
                origin,
                title,
            ),
        )
    }

    private suspend fun resolveBlakite(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return emptyList()
        val cfgText = Regex("""window\.CFG=(\{[\s\S]*?\});""").find(page.text)?.groupValues?.get(1)
            ?: return emptyList()
        val cfg = runCatching { JSONObject(cfgText) }.getOrNull() ?: return emptyList()
        val dataId = cfg.optString("dataId").trim().takeIf { it.isNotEmpty() } ?: return emptyList()
        val format = cfg.optString("format").uppercase()
        val referer = page.url
        val origin = PlaybackHeaders.originOf(referer) ?: return emptyList()
        val base = "https://hugh.cdn.rumble.cloud/video/"
        return coroutineScope {
            listOf(1080 to "haa", 720 to "gaa").map { (height, code) ->
                async {
                    val url = if (format == "M3U8") {
                        "$base$dataId.$code.tar?r_file=chunklist.m3u8&r_type=application%2Fvnd.apple.mpegurl"
                    } else {
                        "$base$dataId.$code.mp4"
                    }
                    mediaStream(
                        spec,
                        Mirror("Blakite", referer),
                        HostMedia(url, format == "M3U8", height),
                        referer,
                        origin,
                        title,
                    )
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun resolveMixdrop(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return emptyList()
        val url = FileHostKit.mixdropUrl(page.text) ?: return emptyList()
        val referer = page.url
        val origin = PlaybackHeaders.originOf(referer) ?: return emptyList()
        return listOfNotNull(
            mediaStream(spec, Mirror("MixDrop", referer), HostMedia(url, false), referer, origin, title),
        )
    }

    private suspend fun resolveDood(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return emptyList()
        val referer = page.url
        val origin = PlaybackHeaders.originOf(referer) ?: return emptyList()
        val media = FileHostKit.doodMedia(page.text, referer, htmlHeaders(referer))
        return media.mapNotNull { mediaStream(spec, Mirror("DoodStream", referer), it, referer, origin, title) }
    }

    private suspend fun resolvePacked(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): List<RawStream> {
        val page = fetchPage(embed, htmlHeaders(REFERER)) ?: return emptyList()
        val referer = page.url
        val origin = PlaybackHeaders.originOf(referer) ?: return emptyList()
        val name = when {
            embed.contains("lplaygo", true) || embed.contains("lulustream", true) -> "LuluStream"
            embed.contains("streamhide", true) -> "StreamHide"
            else -> FileHostKit.prettyHost(FileHostKit.hostOf(embed))
        }
        val media = FileHostKit.packedHlsUrls(page.text, page.url).map { HostMedia(it, true) }
            .ifEmpty {
                MEDIA.findAll(page.text.replace("\\/", "/"))
                    .map { HostMedia(it.value, it.value.contains(".m3u8", true)) }
                    .toList()
            }
        return media.mapNotNull { mediaStream(spec, Mirror(name, referer), it, referer, origin, title) }
    }

    private suspend fun resolveGeneric(
        spec: ServerSpec,
        embed: String,
        title: String,
    ): RawStream? {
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
    ): RawStream? {
        val headers = PlaybackHeaders.forStream(
            referer,
            mapOf("Referer" to referer, "Origin" to origin),
        )
        val hls = url.contains(".m3u8", true)
        val probe = if (hls) probeHls(url, headers) else probeDirect(url, headers)
        if (probe == null && hls) return null
        if (probe != null && probe.height in 1 until Config.MIN_HEIGHT) return null
        return RawStream(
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
        return Probe(master, ManifestKit.bestHeightOf(master, url), manifestAudioLabel(master))
    }

    private suspend fun probeDirect(url: String, headers: Map<String, String>): Probe? {
        if (!probeSegment(url, headers)) return null
        return Probe("", LinkNaming.qualityHeight(url, ""), "")
    }

    internal suspend fun probeSegment(url: String, headers: Map<String, String>): Boolean =
        probeSegmentOnce(url, headers) || probeSegmentOnce(url, withoutPlaybackHeaders(headers))

    private suspend fun probeSegmentOnce(url: String, headers: Map<String, String>): Boolean {
        val response = withTimeoutOrNull(4_000L) {
            runCatching {
                app.get(
                    url,
                    timeout = 4,
                    headers = headers + mapOf("Range" to "bytes=0-2047", "Accept-Encoding" to "identity"),
                )
            }.getOrNull()
        } ?: return false
        if (response.code !in 200..299) return false
        val type = response.headers["Content-Type"].orEmpty().lowercase()
        if (type.startsWith("image/") || type.startsWith("font/") ||
            type.contains("text/html") || type.contains("json")
        ) {
            return false
        }
        val head = withTimeoutOrNull(4_000L) {
            runCatching {
                response.body.byteStream().use { input ->
                    val buffer = ByteArray(2048)
                    val read = input.read(buffer)
                    if (read <= 0) ByteArray(0) else buffer.copyOf(read)
                }
            }.getOrNull()
        } ?: return false
        return segmentHeadLooksPlayable(head)
    }

    internal fun segmentHeadLooksPlayable(head: ByteArray): Boolean {
        if (head.isEmpty()) return false
        val text = String(head, Charsets.ISO_8859_1)
            .trimStart('\uFEFF', '\u0000', ' ', '\r', '\n', '\t')
        if (text.isEmpty()) return false
        return !text.startsWith("#EXTM3U") && !text.startsWith("<") &&
            !text.startsWith("{") && !text.startsWith("[") &&
            !text.startsWith("wOF2") && !text.startsWith("wOFF") &&
            !text.startsWith("OTTO") && !text.startsWith("ttcf") &&
            !text.startsWith("var ") && !text.startsWith("const ") &&
            !text.startsWith("let ") && !text.startsWith("function") &&
            !text.startsWith("(function") && !text.startsWith("!function") &&
            !text.startsWith("import ") && !text.startsWith("/*") &&
            !text.startsWith("//")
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
