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
        val referer = "https://rozgarlelo.modiplay.xyz/"
        val links = LinkedHashSet<String>()
        val pages = cineverseDownloadPages(title, year, type, season, episode)
        coroutineScope {
            val pageJob = async { fetchText(embed, referer) }
            val pageJobs = pages.map { candidate -> async { candidate to fetchText(candidate, referer) } }
            val page = pageJob.await() ?: ""
            if (!htmlLooksLikeChallenge(page)) collectCineverseLinks(page, links)
            for (job in pageJobs) {
                val body = job.await().second
                if (!body.isNullOrBlank() && !htmlLooksLikeChallenge(body)) collectCineverseLinks(body, links)
            }
            if (links.isEmpty()) {
                translateProxy(embed)?.let { proxy ->
                    val body = fetchText(proxy, referer) ?: ""
                    if (!htmlLooksLikeChallenge(body)) collectCineverseLinks(body, links)
                }
                for (candidate in pages) {
                    translateProxy(candidate)?.let { proxy ->
                        val proxied = fetchText(proxy, referer) ?: return@let
                        if (!htmlLooksLikeChallenge(proxied)) collectCineverseLinks(proxied, links)
                    }
                }
            }
        }
        if (links.isEmpty()) return emptyList()
        return coroutineScope {
            links.map { link -> async { resolveCineverseLink(spec, link, title) } }.awaitAll().filterNotNull()
        }
    }

    internal fun collectCineverseLinks(html: String, out: MutableSet<String>) {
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
        Regex("""https?://(?:www\.)?hanerix\.com/f/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { out += "https://hanerix.com/e/${it.groupValues[1]}" }
        Regex("""https?://(?:www\.)?hanerix\.com/e/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { out += "https://hanerix.com/e/${it.groupValues[1]}" }
        Regex("""https?://(?:www\.)?(?:minochinos|callistanise)\.com/download/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { out += "https://minochinos.com/embed/${it.groupValues[1]}" }
        Regex("""https?://(?:www\.)?(?:minochinos|callistanise)\.com/embed/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { out += "https://minochinos.com/embed/${it.groupValues[1]}" }
        Regex("""https?://(?:www\.)?(?:morencius|earnvids)\.[a-z]+/(?:v|embed)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { out += it.value }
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

    internal fun cineverseDownloadPages(
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<String> {
        val cleanTitle = title.replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
        val slug = cleanTitle.lowercase().replace(Regex("""[^a-z0-9]+"""), "-").trim('-')
        if (slug.isBlank()) return emptyList()
        val base = "https://rozgarlelo.modiplay.xyz/download/$slug"
        val releaseYear = year?.take(4)?.toIntOrNull() ?: 0
        if (type == "movie") {
            return if (releaseYear > 0) listOf(base, "$base-$releaseYear") else listOf(base)
        }
        val s = season.coerceAtLeast(1)
        val e = episode.coerceAtLeast(1)
        return listOf("$base-s%02de%02d".format(s, e))
    }

    private suspend fun resolveCineverseLink(
        spec: ServerSpec,
        link: String,
        title: String,
    ): RawStream? {
        val referer = "https://rozgarlelo.modiplay.xyz/"
        var body = fetchText(link, referer)
        if (body.isNullOrBlank() || htmlLooksLikeChallenge(body)) {
            body = translateProxy(link)?.let { fetchText(it, referer) }
        }
        if (body.isNullOrBlank() || htmlLooksLikeChallenge(body)) return null
        val origin = PlaybackHeaders.originOf(link) ?: return null
        val media = FileHostKit.packedHlsUrls(body, link)
            .sortedBy { url ->
                when {
                    url.contains("/hls2/", true) -> 0
                    url.contains("/hls3/", true) -> 1
                    url.contains("/hls4/", true) -> 2
                    else -> 3
                }
            }
            .map { HostMedia(it, true) }
        if (media.isEmpty()) return null
        val label = when {
            link.contains("hanerix", true) -> "StreamHG"
            link.contains("minochinos", true) || link.contains("callistanise", true) ||
                link.contains("morencius", true) || link.contains("earnvids", true) -> "EarnVids"
            else -> FileHostKit.prettyHost(FileHostKit.hostOf(link))
        }
        val headers = PlaybackHeaders.forStream(link, mapOf("Referer" to link, "Origin" to origin))
        // Sequential: the first candidate usually answers in a second, and racing them all would
        // make every miss pay the full timeout instead.
        for (item in media) {
            val probe = FileHostKit.probeHls(item.url, headers, timeoutSec = 5) ?: continue
            if (probe.height in 1 until Config.MIN_HEIGHT) continue
            return RawStream(
                serverId = spec.id,
                serverName = "Multimovies $label",
                url = item.url,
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
