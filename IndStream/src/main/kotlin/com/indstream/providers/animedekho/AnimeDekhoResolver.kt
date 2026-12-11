package com.indstream.providers.animedekho

import com.indstream.Config
import com.indstream.catalog.TitleMatch
import com.indstream.catalog.TmdbService
import com.indstream.shared.CleanMissException
import com.indstream.shared.RawStream
import com.indstream.util.AbyssProxy
import com.indstream.util.FileHostKit
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.util.AnimeKit
import com.indstream.util.LinkNaming
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.probeAudioHeight
import com.indstream.util.probeAudioInlineHeight
import com.lagradost.cloudstream3.app
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object AnimeDekhoResolver : ProviderResolver {

    override val id = "animedekho"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "site embeds"
    override val missMessage = "site embeds returned no streams (soft miss, no breaker trip)"

    private const val BASE = "https://animedekho.tv"
    private const val REST = "$BASE/wp-json/dgt/v1/"
    private const val UA = Config.USER_AGENT
    private const val GATE_WAIT_MS = 5_000L
    private const val GATE_TTL_MS = 20 * 60 * 60 * 1000L

    @Volatile private var gateCookie: String? = null
    @Volatile private var gateCookieAt = 0L
    private val JSON = "application/json".toMediaType()

    private val CARD = Regex(
        """<a\s+class="dgt-card"[^>]*href="([^"]+)"[^>]*data-id="(\d+)"[^>]*>([\s\S]*?)</a>""",
        RegexOption.IGNORE_CASE,
    )
    private val CARD_TITLE = Regex("""<div class="dgt-card__title">([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
    private val CARD_META = Regex("""<div class="dgt-card__meta">([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
    private val NONCE = Regex(""""nonce":"([^"]+)"""")
    private const val SOURCE_BUDGET_MS = 6_000L
    private val MEDIA_URL = Regex("""https?://[^"'\\\s]+?\.(?:m3u8|mp4)(?:\?[^"'\\\s]*)?""", RegexOption.IGNORE_CASE)
    private val IFRAME = Regex("""<iframe[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val SHORTLINK = Regex("""name="shortlink"\s+value="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val PLAYER_URL = Regex(
        """(?:https?:)?//[^\s"'<>]*(?:ravok\.[a-z.]+/video/|abyss(?:player)?\.(?:com|to)/)[^\s"'<>]*""",
        RegexOption.IGNORE_CASE,
    )
    private val VERIFIED_COOKIE = Regex("""dgt_verified=([^;,\s]+)""")
    private val ABYSS_HOST = Regex("""abyss(?:player)?\.(?:com|to)/""", RegexOption.IGNORE_CASE)
    private val RAVOK_VIDEO = Regex("""ravok\.[a-z.]+/video/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)

    internal data class Card(val id: Int, val url: String, val title: String, val year: Int?, val movie: Boolean)
    internal data class Source(val server: String, val audio: String, val embed: String)

    private data class Resolved(
        val url: String,
        val height: Int,
        val m3u8: Boolean,
        val audio: String,
        val referer: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val manifest: String? = null,
        val server: String = "",
    )

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val meta = TmdbService.fetchMeta(ctx.tmdbId, ctx.type)
            ?: throw CleanMissException("no TMDB meta for ${ctx.tmdbId}")
        val title = meta.name?.takeIf { it.isNotBlank() }
            ?: throw CleanMissException("no title for tmdb=${ctx.tmdbId}")
        val year = meta.year?.take(4)?.toIntOrNull()
        val movie = ctx.type == "movie"

        val search = fetchText("$BASE/browse/?q=${URLEncoder.encode(title, "UTF-8")}", "$BASE/", timeoutSec = 15)
            ?: throw CleanMissException("search failed for '$title'")
        val cards = parseCards(search)

        val card: Card
        val episodeId: Int
        val page: String
        if (movie) {
            card = pickCard(cards, title, year, true)
                ?: throw CleanMissException("no movie match for '$title'")
            episodeId = 0
            page = "${card.url}?watch=1"
        } else {
            val found = findEpisode(cards, title, year, ctx.tmdbId, ctx.season, ctx.episode)
                ?: throw CleanMissException("episode S${ctx.season}E${ctx.episode} missing for '$title'")
            card = found.first
            episodeId = found.second
            page = found.third
        }
        val nonce = NONCE.find(search)?.groupValues?.get(1)
            ?: fetchText("$BASE/", "$BASE/", timeoutSec = 10)
                ?.let { NONCE.find(it)?.groupValues?.get(1) }.orEmpty()

        val payload = watch(card.id, episodeId, nonce, page, title)
            ?: throw CleanMissException("watch api failed on '${card.title}'")
        if (payload.optBoolean("gated")) throw CleanMissException("browser check required for '${card.title}'")
        val sources = parseSources(payload)
        if (sources.isEmpty()) throw CleanMissException("no embed sources on '${card.title}'")

        val collected = java.util.Collections.synchronizedList(mutableListOf<List<Resolved>>())
        coroutineScope {
            val gate = Semaphore(4)
            val jobs = sources.map { source ->
                async { collected.add(gate.withPermit { resolveSource(ctx, source) }) }
            }
            withTimeoutOrNull(SOURCE_BUDGET_MS) { jobs.forEach { it.join() } }
            jobs.forEach { it.cancel() }
        }
        val resolved = synchronized(collected) { collected.flatten() }
        val media = if (movie) title else "$title S${ctx.season}E${ctx.episode}"
        val out = resolved.distinctBy { it.url }.mapNotNull { stream ->
            if (stream.height in 1 until Config.MIN_HEIGHT) return@mapNotNull null
            val audio = LinkNaming.languageLabel(stream.audio)
            RawStream(
                serverId = ctx.spec.id,
                serverName = "${ctx.spec.name} ${stream.server}".trim(),
                url = stream.url,
                isM3u8 = stream.m3u8,
                referer = stream.referer,
                qualityHint = stream.height,
                audioPriority = AnimeKit.animeAudioPriority(audio),
                audioLabel = audio,
                mediaLabel = media,
                extraHeaders = stream.headers,
                inlineManifest = stream.manifest,
                verified = stream.manifest != null,
            )
        }
        if (out.isEmpty()) throw CleanMissException("no playable sources on '${card.title}'")
        return out
    }

    internal fun parseCards(html: String): List<Card> = CARD.findAll(html).mapNotNull { match ->
        val url = match.groupValues[1]
        val id = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        val movie = url.contains("/movie/")
        if (!movie && !url.contains("/series/")) return@mapNotNull null
        val body = match.groupValues[3]
        val title = CARD_TITLE.find(body)?.groupValues?.get(1)?.let(::plainText).orEmpty()
        if (title.isBlank()) return@mapNotNull null
        val meta = CARD_META.find(body)?.groupValues?.get(1)?.let(::plainText).orEmpty()
        Card(id, url, title, TitleMatch.parseYear(meta), movie)
    }.distinctBy { it.id }.toList()

    internal fun pickCard(cards: List<Card>, title: String, year: Int?, movie: Boolean): Card? =
        cards.filter { it.movie == movie }
            .filter { TitleMatch.yearMatches(year, it.year) }
            .maxByOrNull { TitleMatch.titleDistance(title, it.title) }
            ?.takeIf { TitleMatch.titleDistance(title, it.title) >= 0.7 }

    private suspend fun findEpisode(
        cards: List<Card>,
        title: String,
        year: Int?,
        tmdbId: Int,
        season: Int,
        episode: Int,
    ): Triple<Card, Int, String>? {
        val wanted = season.coerceAtLeast(1)
        val ranked = cards.asSequence()
            .filter { !it.movie }
            .filter { TitleMatch.yearMatches(year, it.year) }
            .filter { TitleMatch.titleDistance(title, it.title) >= 0.65 }
            .sortedByDescending { TitleMatch.titleDistance(title, it.title) }
            .take(3)
        for (card in ranked) {
            val declared = seasonInTitle(card.title)
            val internal = when {
                declared == null -> wanted
                declared == wanted -> 1
                else -> continue
            }
            val exact = episodeOf(card.id, internal, episode)
            if (exact != null) return Triple(card, exact.first, exact.second)
            if (wanted <= 1) continue
            val absolute = AnimeKit.absoluteEpisode(tmdbId, wanted, episode)
            if (absolute == episode) continue
            val merged = episodeOf(card.id, 1, absolute)
            if (merged != null) return Triple(card, merged.first, merged.second)
        }
        return null
    }

    private fun seasonInTitle(title: String): Int? =
        Regex("""(?i)\bseason\s*0?(\d{1,2})\b|\bs(\d{1,2})\b""")
            .find(title)?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }

    private suspend fun episodeOf(seriesId: Int, season: Int, episode: Int): Pair<Int, String>? {
        val number = if (season <= 0) 1 else season
        val body = fetchText("${REST}episodes?series=$seriesId&season=$number", "$BASE/", timeoutSec = 12)
            ?: return null
        val list = catching { JSONObject(body).optJSONArray("episodes") }.getOrNull() ?: return null
        for (index in 0 until list.length()) {
            val item = list.optJSONObject(index) ?: continue
            if (item.optInt("episode") != episode) continue
            val url = item.optString("url").trim().ifBlank { "$BASE/" }
            return item.optInt("id") to url
        }
        return null
    }

    internal fun parseSources(payload: JSONObject): List<Source> {
        val list = payload.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<Source>(list.length())
        for (index in 0 until list.length()) {
            val item = list.optJSONObject(index) ?: continue
            if (!item.optString("kind").equals("embed", ignoreCase = true)) continue
            if (!item.optBoolean("show_embed", true)) continue
            val embed = item.optString("embed").trim()
            if (!embed.startsWith("http")) continue
            out += Source(
                server = item.optString("server").trim(),
                audio = item.optString("quality").trim(),
                embed = embed,
            )
        }
        return out.distinctBy { it.embed }
    }

    internal suspend fun targetOf(source: Source): String? = when {
        source.embed.contains("/aaa/myth/play2.php") -> decodePlay2(source.embed)
        source.embed.contains("/player.php") || source.embed.contains("/embed/") -> {
            val html = fetchText(source.embed, "$BASE/", timeoutSec = 12) ?: return null
            val iframe = IFRAME.find(html)?.groupValues?.get(1)?.let(::unescapeHtml)
            iframe ?: PLAYER_URL.find(html)?.value?.let(::absoluteUrl)
        }
        else -> source.embed
    }

    private suspend fun resolveSource(ctx: ResolveContext, source: Source): List<Resolved> {
        val target = targetOf(source) ?: return emptyList()
        RAVOK_VIDEO.find(target)?.let { match ->
            return ravokStreams(match.groupValues[1], source.server)
                .map { it.copy(audio = it.audio.ifBlank { source.audio }) }
        }
        if (ABYSS_HOST.containsMatchIn(target)) {
            return AbyssProxy.resolveAll(target).map {
                Resolved(
                    url = it.url,
                    height = it.height,
                    m3u8 = false,
                    audio = it.audioLabel.ifBlank { source.audio },
                    server = source.server,
                )
            }
        }
        return pageStreams(target, source)
    }

    private suspend fun pageStreams(pageUrl: String, source: Source): List<Resolved> {
        val html = fetchText(pageUrl, "$BASE/", timeoutSec = 10) ?: return emptyList()
        val found = LinkedHashSet<String>()
        fun scan(text: String) {
            MEDIA_URL.findAll(text).map { it.value.replace("\\/", "/") }.forEach { found += it }
        }
        scan(html)
        FileHostKit.unpack(html)?.let(::scan)
        if (found.isEmpty()) {
            val inner = IFRAME.find(html)?.groupValues?.get(1)?.let(::unescapeHtml)?.let(::absoluteUrl)
            if (inner != null && inner != pageUrl) {
                fetchText(inner, pageUrl, timeoutSec = 10)?.let { next ->
                    scan(next)
                    FileHostKit.unpack(next)?.let(::scan)
                }
            }
        }
        val origin = runCatching { java.net.URI(pageUrl) }.getOrNull()
            ?.let { "${it.scheme}://${it.host}" }.orEmpty()
        val headers = buildMap {
            put("User-Agent", HttpKit.userAgent)
            put("Referer", pageUrl)
            if (origin.isNotBlank()) put("Origin", origin)
        }
        return found.map {
            Resolved(
                url = it,
                height = ManifestKit.resolutionFromUrl(it),
                m3u8 = it.contains(".m3u8", true),
                audio = source.audio,
                referer = pageUrl,
                headers = headers,
                server = source.server,
            )
        }
    }

    internal fun decodePlay2(url: String): String? {
        val raw = Regex("""[?&]id=([^&]+)""").find(url)?.groupValues?.get(1) ?: return null
        val encoded = catching { URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
        val bare = encoded.trimEnd('=')
        val padded = bare + "=".repeat((4 - bare.length % 4) % 4)
        val bytes = catching { Base64.getDecoder().decode(padded) }.getOrNull()
            ?: catching { Base64.getUrlDecoder().decode(padded) }.getOrNull()
            ?: return null
        return String(bytes, Charsets.UTF_8).trim().takeIf { it.startsWith("http") }
    }

    private suspend fun ravokStreams(videoId: String, server: String): List<Resolved> {
        val origin = AnimeKit.RAVOK_PLAYER
        val referer = "$origin/"
        val headers = mapOf("Referer" to referer, "Origin" to origin)
        val url = AnimeKit.resolvePlayerApi(origin, videoId, referer) ?: return emptyList()
        val master = fetchText(url, referer, 4, headers)?.takeIf { it.contains("#EXTM3U", true) }
        val (label, height) = if (master != null) {
            probeAudioInlineHeight(master)
        } else {
            probeAudioHeight(url, referer)
        }
        if (height in 1 until Config.MIN_HEIGHT) return emptyList()
        return listOf(
            Resolved(
                url = url,
                height = height,
                m3u8 = url.contains(".m3u8", ignoreCase = true),
                audio = label,
                referer = referer,
                headers = headers,
                manifest = master?.takeIf { it.contains("#EXT-X-STREAM-INF", true) },
                server = server,
            ),
        )
    }

    private suspend fun watch(
        postId: Int,
        episodeId: Int,
        nonce: String,
        page: String,
        title: String,
    ): JSONObject? {
        val payload = JSONObject().put("post_id", postId).put("episode_id", episodeId).toString()
        var cookie = cachedGateCookie()
        repeat(3) {
            val response = withTimeoutOrNull(10_000L) {
                catching {
                    app.post(
                        "${REST}watch",
                        headers = buildMap {
                            put("User-Agent", UA)
                            put("Content-Type", "application/json")
                            put("Referer", page)
                            if (nonce.isNotBlank()) put("X-WP-Nonce", nonce)
                            if (cookie.isNotBlank()) put("Cookie", "dgt_verified=$cookie")
                        },
                        requestBody = payload.toRequestBody(JSON),
                        timeout = 15,
                    )
                }.getOrNull()
            } ?: return null
            if (response.code in 200..299) {
                val json = catching { JSONObject(response.text) }.getOrNull()
                if (json == null || !json.optBoolean("gated")) return json
                val gate = json.optString("gate").takeIf { it.startsWith("http") } ?: gateUrl(page, title)
                cookie = unlock(gate).orEmpty()
                if (cookie.isBlank()) return json
                storeGateCookie(cookie)
            } else if (response.code == 403) {
                cookie = unlock(gateUrl(page, title)).orEmpty()
                if (cookie.isBlank()) return null
                storeGateCookie(cookie)
            } else {
                return null
            }
        }
        return null
    }

    private suspend fun unlock(gateUrl: String): String? = withContext(Dispatchers.IO) {
        val client = app.baseClient.newBuilder()
            .followRedirects(false)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
        fun call(url: String, referer: String? = null): Response? = catching {
            client.newCall(
                Request.Builder().url(url).header("User-Agent", UA)
                    .apply { if (referer != null) header("Referer", referer) }
                    .build(),
            ).execute()
        }.getOrNull()
        fun verifiedOf(reply: Response): String? = reply.headers.values("Set-Cookie")
            .firstNotNullOfOrNull { VERIFIED_COOKIE.find(it)?.groupValues?.get(1) }

        val gate = call(gateUrl) ?: return@withContext null
        gate.use outer@ { response ->
            verifiedOf(response)?.let { return@outer it }
            val link = SHORTLINK.find(response.body.string())
                ?.groupValues?.get(1)?.let(::unescapeHtml)
                ?.takeIf { it.startsWith("http") }
                ?: return@outer null
            var waitMs = GATE_WAIT_MS
            repeat(3) {
                delay(waitMs)
                val verify = call(link, gateUrl) ?: return@outer null
                verify.use { reply ->
                    verifiedOf(reply)?.let { return@outer it }
                    reply.body.string()
                }
                waitMs *= 2
            }
            null
        }
    }

    private fun gateUrl(page: String, title: String): String =
        "$BASE/?dgt_gate=1&next=${URLEncoder.encode(page, "UTF-8")}&t=${URLEncoder.encode(title, "UTF-8")}"

    private fun cachedGateCookie(): String =
        gateCookie?.takeIf { System.currentTimeMillis() - gateCookieAt < GATE_TTL_MS }.orEmpty()

    private fun storeGateCookie(value: String) {
        gateCookie = value
        gateCookieAt = System.currentTimeMillis()
    }

    private fun absoluteUrl(raw: String): String {
        val text = unescapeHtml(raw)
        return if (text.startsWith("//")) "https:$text" else text
    }

    private fun plainText(raw: String): String =
        unescapeHtml(raw.replace(Regex("<[^>]+>"), " ")).replace(Regex("""\s+"""), " ").trim()

    private fun unescapeHtml(raw: String): String = raw
        .replace("&#039;", "'").replace("&#8217;", "'").replace("&#8211;", "-")
        .replace("&quot;", "\"").replace("&#038;", "&").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">")
        .trim()
}
