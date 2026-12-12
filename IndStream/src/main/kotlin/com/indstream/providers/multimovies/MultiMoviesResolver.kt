package com.indstream.providers.multimovies

import com.indstream.Config

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.util.PlaybackHeaders
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.util.FileHostKit
import com.indstream.util.GatewayKit
import com.indstream.util.HostMedia
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.heightHintOf
import com.indstream.util.htmlLooksLikeChallenge
import com.indstream.util.okHeaders
import com.indstream.providers.gdmirror.GdMirrorResolver
import com.indstream.providers.modiplay.ModiplayKit
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.indstream.providers.ResolveSupport
import com.indstream.providers.vidbolt.VidBoltResolver
import com.indstream.providers.vidrift.VidriftResolver
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object MultiMoviesResolver : ProviderResolver {
    override val id = "multimovies"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "embed index"
    override val missMessage = "no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val (title, year) = GatewayKit.titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val bases = (listOfNotNull(Domains.base("multimovies")) +
            listOf("https://m1.multimovies.courses", "https://multimovies.wtf")).distinct()
        val queries = searchQueries(title)
        var base = ""
        var posts = emptyList<String>()
        for (candidate in bases) {
            val apiTexts = fetchAll(queries) { query ->
                withTimeoutOrNull(12_000L) {
                    catching {
                        app.get("$candidate/api/search?q=${enc(query)}&limit=20", timeout = 12, headers = okHeaders(candidate)).text
                    }.getOrNull()
                }?.takeIf { !htmlLooksLikeChallenge(it) }
            }
            val apiHits = LinkedHashMap<String, String>()
            apiTexts.forEach { text ->
                multimoviesApiHits(text, candidate, type)?.forEach { apiHits.putIfAbsent(it.first, it.second) }
            }
            posts = rankPosts(apiHits.toList(), title, year)
            if (posts.isNotEmpty()) { base = candidate; break }
            val htmlTexts = fetchAll(queries) { query ->
                withTimeoutOrNull(12_000L) {
                    catching {
                        app.get("$candidate/search?q=${enc(query)}", timeout = 12, headers = okHeaders(candidate)).text
                    }.getOrNull()
                }?.takeIf { !it.isNullOrBlank() && !htmlLooksLikeChallenge(it) }
            }
            val htmlHits = LinkedHashMap<String, String>()
            htmlTexts.forEach { html ->
                (GatewayKit.titleHits(html, candidate) + GatewayKit.ariaHits(html, candidate) + GatewayKit.posterHits(html, candidate))
                    .forEach { htmlHits.putIfAbsent(it.first, it.second) }
            }
            posts = rankPosts(htmlHits.toList(), title, year)
            if (posts.isNotEmpty()) { base = candidate; break }
            if (base.isBlank()) base = candidate
        }
        if (posts.isEmpty()) throw CleanMissException("no title match")
        for (postUrl in posts.take(2)) {
            val post = fetchText(postUrl, base) ?: continue
            if (htmlLooksLikeChallenge(post)) continue
            val embeds = multimoviesEmbeds(post, postUrl).take(8)
            if (embeds.isEmpty()) continue
            val resolved = resolveEmbeds(spec, embeds, postUrl, tmdbId, title, year, type, season, episode)
            val out = resolved.filter { it.url.startsWith("http") && !PLACEHOLDER_URL.containsMatchIn(it.url) }.map {
                val normalized = if (it.serverName != spec.name) it.copy(mediaLabel = title)
                else it.copy(serverId = spec.id, serverName = spec.name, mediaLabel = title)
                if (normalized.verified) normalized else normalized.copy(verifyHlsContent = true)
            }.distinctBy { it.url }
            if (out.isNotEmpty()) return out.take(GatewayKit.MAX_FILE_LINKS)
        }
        throw CleanMissException("no embeds")
    }

    /** Runs every search query at once: the site answers a matching query in ~1s, so waiting on
     *  the narrowing variants one after another costs seconds for no gain. */
    private suspend fun fetchAll(queries: List<String>, fetch: suspend (String) -> String?): List<String> =
        coroutineScope { queries.map { query -> async { fetch(query) } }.awaitAll() }.filterNotNull()

    private suspend fun resolveEmbeds(
        spec: ServerSpec,
        embeds: List<String>,
        postUrl: String,
        tmdbId: Int,
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val collected = java.util.Collections.synchronizedList(mutableListOf<List<RawStream>>())
        withTimeoutOrNull(EMBED_BUDGET_MS) {
            embeds.map { embed ->
                async { collected.add(resolveEmbed(spec, embed, postUrl, tmdbId, title, year, type, season, episode)) }
            }.awaitAll()
        }
        return synchronized(collected) { collected.flatten() }
    }

    private suspend fun resolveEmbed(
        spec: ServerSpec,
        embed: String,
        postUrl: String,
        tmdbId: Int,
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val started = System.currentTimeMillis()
        val custom = when (multimoviesEmbedProvider(embed)) {
            "vidrift" -> runCatching {
                VidriftResolver.resolve(
                    ResolveContext(
                        spec.copy(recordHealth = false), tmdbId, null, type, season, episode,
                        ServerIdType.TMDB, tmdbId.toString(), "", "",
                    ),
                )
            }.getOrDefault(emptyList())
            "vidbolt" -> {
                val vidbolt = ServerFarm.allServers.firstOrNull { it.id == "vidbolt" }
                if (vidbolt == null) emptyList()
                else runCatching {
                    VidBoltResolver.resolve(
                        ResolveContext(
                            vidbolt.copy(id = spec.id, name = spec.name, recordHealth = false),
                            tmdbId, null, type, season, episode,
                            ServerIdType.TMDB, tmdbId.toString(), "", "",
                        ),
                    )
                }.getOrDefault(emptyList())
            }
            "vidout" -> runCatching {
                resolveVidout(spec.copy(recordHealth = false), tmdbId, type, season)
            }.getOrDefault(emptyList())
            "gdmirror" -> runCatching {
                // GD Mirror keys movies by IMDB id, and the embed URL already carries it.
                GdMirrorResolver.resolve(
                    ResolveContext(
                        spec.copy(recordHealth = false), tmdbId, IMDB_IN_EMBED.find(embed)?.value,
                        type, season, episode, ServerIdType.TMDB, tmdbId.toString(), "", "",
                    ),
                )
            }.getOrDefault(emptyList())
            "cineverse" -> runCatching {
                resolveCineverse(
                    spec.copy(recordHealth = false), embed, title, year,
                    type, season, episode,
                )
            }.getOrDefault(emptyList())
            else -> emptyList()
        }
        if (custom.isNotEmpty()) return custom
        // A dedicated resolver that spent its budget means this host has nothing for the title;
        // re-fetching the same page generically only adds latency.
        if (System.currentTimeMillis() - started > 1_500) return emptyList()
        val embedSpec = spec.copy(
            id = "mm-embed",
            movieUrl = embed,
            tvUrl = embed,
            referer = postUrl,
            isJsonApi = false,
            timeoutSec = 3,
            recordHealth = false,
        )
        return runCatching {
            withTimeoutOrNull(3_000L) {
                ResolveSupport.resolveOne(embedSpec, 0, null, type, season, episode, ServerIdType.TMDB)
            }.orEmpty()
        }.getOrDefault(emptyList()).map {
            it.copy(
                serverId = spec.id,
                serverName = "${spec.name} ${FileHostKit.prettyHost(FileHostKit.hostOf(embed))}",
                mediaLabel = title,
            )
        }
    }

    internal fun searchQueries(title: String): List<String> {
        val beforeDash = title.substringBefore(" - ").trim()
        val beforeColon = title.substringBefore(":").trim()
        val main = beforeColon.substringBefore(" - ").substringBefore("(").trim()
        val words = main.split(Regex("""\s+""")).filter { it.length > 1 }
        return buildList {
            add(title.trim())
            add(beforeDash)
            add(beforeColon)
            if (main.length >= 3) add(main)
            if (words.size > 2) add(words.take(2).joinToString(" "))
            if (words.size > 1) add(words.first())
        }.filter { it.isNotBlank() }.distinct()
    }

    internal fun rankPosts(hits: List<Pair<String, String>>, title: String, year: String?): List<String> {
        val wantedYear = year?.toIntOrNull()
        val trailingYear = Regex("""\s*[\(\[]?(?:19|20)\d{2}[\)\]]?\s*$""")
        return hits.map { (url, label) ->
            val bare = label.replace(trailingYear, "").trim()
            val distance = maxOf(
                TitleMatch.titleDistance(title, bare),
                TitleMatch.titleDistance(bare, title),
            )
            val yearScore = if (wantedYear != null && TitleMatch.parseYear(label) == wantedYear) 1 else 0
            Triple(url, distance, yearScore)
        }.filter { it.second >= 0.7 }
            .sortedWith(compareByDescending<Triple<String, Double, Int>> { it.third }.thenByDescending { it.second })
            .map { it.first }
            .take(4)
    }

    internal fun multimoviesEmbeds(html: String, base: String): List<String> {
        val text = html.replace("&amp;", "&")
        val doc = Jsoup.parse(text, base)
        val out = LinkedHashMap<String, Unit>()
        doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
            val src = iframe.attr("abs:src").ifBlank { iframe.attr("data-src") }
                .trim().replace("&amp;", "&")
            if (src.startsWith("http") && MULTIMOVIES_EMBED_RE.containsMatchIn(src)) out[src] = Unit
        }
        doc.select("[data-url]").forEach { chip ->
            val src = chip.attr("data-url").trim().replace("&amp;", "&")
            if (src.startsWith("http") && MULTIMOVIES_EMBED_RE.containsMatchIn(src)) out[src] = Unit
        }
        Regex("""https?://[^\s"'<>\\]+""").findAll(text).forEach { m ->
            val url = m.value.trimEnd('"', '\'', ',', ';').replace("&amp;", "&")
            if (url.startsWith("http") && MULTIMOVIES_EMBED_RE.containsMatchIn(url)) out[url] = Unit
        }
        return out.keys.toList()
    }

    internal fun multimoviesApiHits(
        jsonText: String,
        base: String,
        type: String? = null,
    ): List<Pair<String, String>> {
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val wanted = when (type) {
            "movie" -> "movie"
            "tv", "series" -> "tv"
            else -> null
        }
        val out = LinkedHashMap<String, String>()
        val arrays = listOf("results", "movies", "tv_shows")
        arrays.forEach { key ->
            val arr = root.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val kind = item.optString("type").trim().lowercase()
                if (wanted != null && kind.isNotBlank() && kind != wanted) continue
                val path = item.optString("url").trim()
                val title = item.optString("title").trim().ifBlank { item.optString("name").trim() }
                if (path.isBlank() || title.isBlank()) continue
                val year = item.optInt("year", 0)
                val label = if (year > 0) "$title ($year)" else title
                val href = if (path.startsWith("http")) path else base.trimEnd('/') + "/" + path.trimStart('/')
                out.putIfAbsent(href, label)
            }
        }
        return out.map { it.key to it.value }
    }

    internal fun multimoviesEmbedProvider(url: String): String? = when {
        url.contains("vidrift.net", ignoreCase = true) -> "vidrift"
        url.contains("vidbolt.xyz", ignoreCase = true) -> "vidbolt"
        url.contains("vidout.pages.dev", ignoreCase = true) -> "vidout"
        url.contains("theneozen", ignoreCase = true) ||
            url.contains("iqsmartgames", ignoreCase = true) -> "gdmirror"
        url.contains("modiplay", ignoreCase = true) -> "cineverse"
        else -> null
    }

    internal fun vidoutUrls(body: String): List<String> {
        val text = body.trim()
        if (text.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        fun add(value: String?) {
            val u = value?.trim().orEmpty()
            if (u.contains("{")) return
            if (u.startsWith("http") && (u.contains(".m3u8", true) || u.contains(".mp4", true))) out.add(u)
        }
        fun walk(value: Any?) {
            when (value) {
                is org.json.JSONObject -> value.keys().forEach { key -> walk(value.opt(key)) }
                is org.json.JSONArray -> for (i in 0 until value.length()) walk(value.opt(i))
                is String -> add(value)
            }
        }
        runCatching {
            if (text.startsWith("[")) walk(org.json.JSONArray(text)) else walk(org.json.JSONObject(text))
        }
        if (out.isEmpty()) text.lineSequence().forEach(::add)
        return out.toList()
    }

    internal suspend fun resolveVidout(
        spec: ServerSpec, tmdbId: Int, type: String, season: Int,
    ): List<RawStream> {
        val path = if (type == "movie") "movie/$tmdbId" else "tv/$tmdbId/S${season.coerceAtLeast(1)}.json"
        val body = fetchText(
            "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main/hls/$path",
            timeoutSec = 10,
        ) ?: return emptyList()
        return vidoutUrls(body).map { url ->
            RawStream(
                serverId = spec.id, serverName = spec.name, url = url,
                isM3u8 = url.contains(".m3u8", true),
                referer = "https://vidout.pages.dev/",
                qualityHint = heightHintOf(url),
                extraHeaders = mapOf("Referer" to "https://vidout.pages.dev/"),
            )
        }
    }

    internal suspend fun resolveCineverse(
        spec: ServerSpec,
        embed: String,
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val pages = listOf(embed) + ModiplayKit.downloadPages(title, year, type, season, episode)
        val links = ModiplayKit.collectFromPages(pages)
        if (links.isEmpty()) return emptyList()
        return ModiplayKit.resolve(spec, links, title)
    }

    internal fun collectCineverseLinks(html: String, out: MutableSet<String>) =
        ModiplayKit.collectLinks(html, out)

    internal fun translateProxy(url: String): String? = ModiplayKit.translateProxy(url)

    internal fun cineverseDownloadPages(
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<String> = ModiplayKit.downloadPages(title, year, type, season, episode)

    /** Wall-clock budget for the embed fan-out: whatever resolved by then is returned. */
    private const val EMBED_BUDGET_MS = 6_000L

    private val IMDB_IN_EMBED = Regex("""tt\d{7,8}""")

    private val PLACEHOLDER_URL = Regex("""\{\w+\}|api_key=\.\.\.$""")
    private val MULTIMOVIES_EMBED_RE = Regex(
        """(?i)(vidrift|vidbolt|vidout|modiplay|theneozen|iqsmartgames|hdplay4u|streamvaultsrc|cinesrc|""" +
            """filmu|vsembed|vidnest|vidfast|vidup|ythd|vidrock|vidlink|insertunit|2embed|vidsrc|""" +
            """streamtape|filemoon|mixdrop|upcloud|streamwish|dood|moviesnexus)""",
    )
}
