package com.indstream.util

import com.indstream.Config

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.util.AbyssProxy
import com.indstream.shared.CleanMissException
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.catalog.TmdbService

internal object AnimeKit {

    internal val ANIME_CATALOGS = listOf("https://animesalt.cx", "https://watchanimeworld.one")

    @Volatile
    private var animeCatalog = ANIME_CATALOGS.first()
    internal const val ANIME_PLAYER = "https://play.zephyrix.org"
    internal const val RAVOK_PLAYER = "https://ravok.buzz"
    internal const val ANIME_INDEX = "https://hianime.at"
    internal const val ANIME_EMBED = "ZokoAnime"
    internal const val ANIME_EMBED_REFERER = "https://zokoanime.video/"
    internal const val ANIME_OBF_KEY = "otaku-embed-v1"

    internal fun animeCatalogReferer(): String = "$animeCatalog/"

    data class AnimeCard(val url: String, val title: String, val movie: Boolean)
    data class AnimeRow(val id: String, val title: String, val kind: String)
    data class AnimeServer(val name: String, val type: String, val url: String)

    internal val ANIME_EPISODE_RE = Regex("""/episode/[a-z0-9-]+?-(\d+)x(\d+)/""", RegexOption.IGNORE_CASE)
    internal val ANIME_CARD_RE = Regex(
        """<article class="post[^"]*"(.*?)</article>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    internal val ANIME_TITLE_RE = Regex(
        """<h2 class="entry-title"[^>]*>(.*?)</h2>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    internal val ANIME_CARD_LINK_RE = Regex("""href="([^"]+)"[^>]*class="lnk-blk"""", RegexOption.IGNORE_CASE)
    internal val ANIME_EPISODE_HREF_RE = Regex("""href="([^"]*/episode/[^"]+)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_SEASON_ATTR = Regex("""data-season="(\d+)"""")
    internal val ANIME_POST_ATTR = Regex("""data-post="(\d+)"""")
    internal val ANIME_LI_POST_ATTR = Regex("""id="post-(\d+)"""")
    internal val ANIME_PLAYER_RE = Regex("""play\.zephyrix\.org/video/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
    internal val ANIME_RAVOK_RE = Regex("""ravok\.[a-z]+/video/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
    internal val ANIME_ABYSS_DATA_RE = Regex("""player\.php\?data=([^"'&\s]+)""", RegexOption.IGNORE_CASE)
    internal val ANIME_ABYSS_HOST_RE = Regex("""abyss(?:player)?\.(?:com|to)""", RegexOption.IGNORE_CASE)

    internal data class AnimeAbyssLink(val language: String, val url: String)

    internal val ANIME_ROW_RE = Regex("""<a\s[^>]*class="[^"]*dynamic-name[^"]*"[^>]*>""", RegexOption.IGNORE_CASE)
    internal val ANIME_HREF_ATTR = Regex("""href="([^"]*)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_TITLE_ATTR = Regex("""title="([^"]*)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_KIND_RE = Regex("""<span class="fdi-item[^"]*">\s*([^<]*?)\s*<""", RegexOption.IGNORE_CASE)
    internal val ANIME_EPISODE_TAG_RE = Regex("""<a\s[^>]*data-number="[^"]*"[^>]*>""", RegexOption.IGNORE_CASE)
    internal val ANIME_NUMBER_ATTR = Regex("""data-number="(\d+)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_ID_ATTR = Regex("""data-id="(\d+)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_SERVER_TAG_RE = Regex(
        """<div\s[^>]*class="[^"]*server-item[^"]*"[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    internal val ANIME_SERVER_NAME_ATTR = Regex("""data-server-name="([^"]*)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_SERVER_TYPE_ATTR = Regex("""data-type="([^"]*)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_SERVER_HASH_ATTR = Regex("""data-hash="([^"]*)"""", RegexOption.IGNORE_CASE)
    internal val ANIME_BLOB_RE = Regex("""window\.__P\s*=\s*"([^"]+)"""")

    internal fun animeHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to HttpKit.userAgent,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to referer,
    )

    internal fun animeAjaxHeaders(referer: String): Map<String, String> =
        animeHeaders(referer) + ("X-Requested-With" to "XMLHttpRequest")

    internal fun animeUnescape(text: String): String = text
        .replace("&#039;", "'").replace("&#8217;", "'").replace("&#8211;", "-")
        .replace("&quot;", "\"").replace("&amp;", "&").replace("&#038;", "&")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace(Regex("<[^>]+>"), "")
        .trim()

    internal fun animeTitleScore(query: String, candidate: String): Double =
        TitleMatch.titleVariants(query).maxOfOrNull { TitleMatch.titleDistance(it, candidate) } ?: 0.0

    internal fun animeTitleCovers(query: String, candidate: String): Boolean {
        val tokens = TitleMatch.normalizeTitle(candidate).split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return false
        return TitleMatch.titleVariants(query).any { variant ->
            val queryTokens = variant.split(' ').filter { it.isNotBlank() }
            queryTokens.isNotEmpty() && queryTokens.all { q -> tokens.any { it.startsWith(q) } }
        }
    }

    internal fun parseAnimeCards(html: String): List<AnimeCard> = ANIME_CARD_RE.findAll(html).mapNotNull { card ->
        val block = card.groupValues[1]
        val title = ANIME_TITLE_RE.find(block)?.groupValues?.get(1)?.let(::animeUnescape).orEmpty()
        val href = ANIME_CARD_LINK_RE.find(block)?.groupValues?.get(1)?.trim().orEmpty()
        if (title.isBlank() || href.isBlank()) return@mapNotNull null
        val movie = href.contains("/movies/")
        if (!movie && !href.contains("/series/")) return@mapNotNull null
        AnimeCard(href, title, movie)
    }.distinctBy { it.url }.toList()

    internal fun pickAnimeCard(cards: List<AnimeCard>, title: String, year: Int?, movie: Boolean): AnimeCard? {
        val typed = cards.filter { it.movie == movie }.ifEmpty { cards }
        fun pick(withYear: Boolean): AnimeCard? = typed
            .filter { !withYear || TitleMatch.yearMatches(year, TitleMatch.parseYear(it.title)) }
            .filter { animeTitleCovers(title, it.title) }
            .maxByOrNull { animeTitleScore(title, it.title) }
            ?.takeIf { animeTitleScore(title, it.title) >= 0.7 }
        return pick(true) ?: pick(false)
    }

    internal fun animePostId(html: String): String? =
        ANIME_POST_ATTR.find(html)?.groupValues?.get(1) ?: ANIME_LI_POST_ATTR.find(html)?.groupValues?.get(1)

    internal fun animeSeasonNumbers(html: String): List<Int> =
        ANIME_SEASON_ATTR.findAll(html).mapNotNull { it.groupValues[1].toIntOrNull() }.distinct().sorted().toList()

    internal fun animeEpisodeLinks(html: String): List<String> =
        ANIME_EPISODE_HREF_RE.findAll(html).map { it.groupValues[1] }.distinct().toList()

    internal fun animeEpisodeSeason(url: String): Int? =
        ANIME_EPISODE_RE.find(url)?.groupValues?.get(1)?.toIntOrNull()

    internal fun animeEpisodeNumber(url: String): Int? =
        ANIME_EPISODE_RE.find(url)?.groupValues?.get(2)?.toIntOrNull()

    internal fun pickAnimeEpisodeByNumber(links: List<String>, episode: Int): String? =
        links.firstOrNull { animeEpisodeNumber(it) == episode }

    internal fun pickAnimeEpisodeByPosition(links: List<String>, episode: Int): String? {
        if (episode <= 0) return null
        return links.sortedBy { animeEpisodeNumber(it) ?: Int.MAX_VALUE }.getOrNull(episode - 1)
    }

    internal fun animeBucketGuess(episode: Int, maxSeason: Int, maxEpisode: Int): Int {
        if (episode <= 1 || maxSeason <= 1 || maxEpisode <= 1) return 1
        val guess = 1.0 + (episode - 1).toDouble() * (maxSeason - 1) / (maxEpisode - 1)
        return guess.toInt().coerceIn(1, maxSeason)
    }

    internal fun animePlayerId(html: String): String? =
        ANIME_PLAYER_RE.find(html)?.groupValues?.get(1)

    internal fun animeAbyssLinks(html: String): List<AnimeAbyssLink> =
        ANIME_ABYSS_DATA_RE.findAll(html)
            .flatMap { match -> animeAbyssData(match.groupValues[1]).asSequence() }
            .distinctBy { it.url }
            .toList()

    internal fun animeAbyssData(encoded: String): List<AnimeAbyssLink> {
        val decoded = runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }
            .getOrDefault(encoded)
            .replace(' ', '+')
        val bytes = runCatching { java.util.Base64.getDecoder().decode(decoded) }.getOrNull()
            ?: runCatching { java.util.Base64.getUrlDecoder().decode(decoded) }.getOrNull()
            ?: return emptyList()
        val array = runCatching { org.json.JSONArray(String(bytes, Charsets.UTF_8)) }.getOrNull()
            ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("link").trim()
            if (!ANIME_ABYSS_HOST_RE.containsMatchIn(url)) return@mapNotNull null
            AnimeAbyssLink(item.optString("language").trim(), url)
        }
    }

    internal fun animeRavokId(html: String): String? =
        ANIME_RAVOK_RE.find(html)?.groupValues?.get(1)

    internal suspend fun findAnimeEpisode(
        seriesHtml: String,
        season: Int,
        episode: Int,
        fetchSeason: suspend (Int) -> String?,
    ): String? {
        if (episode <= 0) return null
        val seasons = animeSeasonNumbers(seriesHtml)
        if (seasons.isEmpty()) return null
        val rendered = animeEpisodeLinks(seriesHtml)
        val renderedSeason = rendered.firstNotNullOfOrNull { animeEpisodeSeason(it) }
        val maxEpisode = rendered.mapNotNull { animeEpisodeNumber(it) }.maxOrNull() ?: 0
        val cache = HashMap<Int, List<String>>()
        if (renderedSeason != null) cache[renderedSeason] = rendered

        suspend fun links(seasonNumber: Int): List<String>? {
            if (seasonNumber !in seasons) return null
            cache[seasonNumber]?.let { return it }
            val html = fetchSeason(seasonNumber) ?: return null
            val parsed = animeEpisodeLinks(html)
            cache[seasonNumber] = parsed
            return parsed
        }

        val top = seasons.last()
        val candidates = LinkedHashSet<Int>()
        if (season > 1) candidates += season
        val guess = animeBucketGuess(episode, top, if (maxEpisode > 0) maxEpisode else episode)
        candidates += guess
        candidates += guess - 1
        candidates += guess + 1
        candidates += top
        candidates += 1

        var budget = 4
        for (seasonNumber in candidates) {
            if (seasonNumber !in seasons) continue
            if (!cache.containsKey(seasonNumber)) {
                if (budget <= 0) continue
                budget--
            }
            val list = links(seasonNumber) ?: continue
            if (seasonNumber == season && season > 1) {
                pickAnimeEpisodeByPosition(list, episode)?.let { return it }
            }
            pickAnimeEpisodeByNumber(list, episode)?.let { return it }
        }
        return null
    }

    internal fun animeCatalogCandidates(): List<String> {
        val first = animeCatalog
        return listOf(first) + ANIME_CATALOGS.filter { it != first }
    }

    internal fun animeCatalogOf(url: String): String? =
        ANIME_CATALOGS.firstOrNull { url.startsWith("$it/") || url == it }

    internal fun animeWithCatalog(url: String, base: String): String =
        url.replaceFirst(Regex("""^https?://[^/]+"""), base)

    internal suspend fun searchAnimeCards(keyword: String): List<AnimeCard> {
        val path = "/?s=${java.net.URLEncoder.encode(keyword, "UTF-8")}"
        for (base in animeCatalogCandidates()) {
            try {
                val cards = parseAnimeCards(
                    app.get("$base$path", timeout = 15, headers = animeHeaders("$base/")).text,
                )
                if (cards.isNotEmpty()) {
                    animeCatalog = base
                    return cards
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w("IndStream", "anime catalog search failed (${base.take(40)}): ${e.message}")
            }
        }
        return emptyList()
    }

    internal suspend fun fetchAnimePage(url: String): String? {
        val candidates = LinkedHashSet<String>().apply {
            add(url)
            animeCatalogCandidates().forEach { add(animeWithCatalog(url, it)) }
        }
        for (candidate in candidates) {
            try {
                val html = app.get(candidate, timeout = 15, headers = animeHeaders(animeCatalogReferer())).text
                if (html.isNotBlank()) {
                    animeCatalogOf(candidate)?.let { animeCatalog = it }
                    return html
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w("IndStream", "anime page failed (${candidate.take(60)}): ${e.message}")
            }
        }
        return null
    }

    internal suspend fun animeSeasonHtml(post: String, season: Int): String? {
        for (base in animeCatalogCandidates()) {
            try {
                val html = app.get(
                    "$base/wp-admin/admin-ajax.php?action=action_select_season&season=$season&post=$post",
                    timeout = 12, headers = animeAjaxHeaders("$base/"),
                ).text
                if (html.isNotBlank()) {
                    animeCatalog = base
                    return html
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w("IndStream", "anime season $season failed (${base.take(40)}): ${e.message}")
            }
        }
        return null
    }

    internal suspend fun animePlayerStream(playerId: String): String? =
        resolvePlayerApi(ANIME_PLAYER, playerId, animeCatalogReferer())

    internal suspend fun resolvePlayerApi(origin: String, playerId: String, referer: String): String? = try {
        val body = app.post(
            "$origin/player/index.php?data=$playerId&do=getVideo",
            timeout = 20,
            headers = mapOf(
                "User-Agent" to HttpKit.userAgent,
                "X-Requested-With" to "XMLHttpRequest",
                "Origin" to origin,
                "Referer" to referer,
            ),
            data = mapOf("hash" to playerId, "r" to referer),
        ).text
        val json = org.json.JSONObject(body)
        json.optString("securedLink").takeIf { it.isNotBlank() }
            ?: json.optString("videoSource").takeIf { it.isNotBlank() }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        Log.w("IndStream", "player API failed: ${e.message}")
        null
    }

    internal fun parseAnimeRows(html: String): List<AnimeRow> = ANIME_ROW_RE.findAll(html).mapNotNull { match ->
        val tag = match.value
        val href = ANIME_HREF_ATTR.find(tag)?.groupValues?.get(1)?.trim().orEmpty()
        val id = Regex("""-(\d+)/?$""").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
        val title = animeUnescape(ANIME_TITLE_ATTR.find(tag)?.groupValues?.get(1).orEmpty())
        if (title.isBlank()) return@mapNotNull null
        val tail = html.substring(match.range.last + 1, minOf(html.length, match.range.last + 700))
        AnimeRow(id, title, ANIME_KIND_RE.find(tail)?.groupValues?.get(1)?.trim().orEmpty())
    }.distinctBy { it.id }.toList()

    internal fun pickAnimeRow(rows: List<AnimeRow>, title: String, movie: Boolean): AnimeRow? {
        fun kindScore(row: AnimeRow): Int = when {
            movie && row.kind.equals("MOVIE", true) -> 2
            !movie && row.kind.equals("TV", true) -> 2
            movie || row.kind.equals("MOVIE", true) -> 0
            else -> 1
        }
        return rows.filter { animeTitleCovers(title, it.title) }
            .maxWithOrNull(compareBy({ kindScore(it) }, { animeTitleScore(title, it.title) }))
            ?.takeIf { animeTitleScore(title, it.title) >= 0.7 }
    }

    internal fun parseAnimeEpisodes(html: String): List<Pair<Int, String>> =
        ANIME_EPISODE_TAG_RE.findAll(html).mapNotNull { match ->
            val number = ANIME_NUMBER_ATTR.find(match.value)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            val id = ANIME_ID_ATTR.find(match.value)?.groupValues?.get(1) ?: return@mapNotNull null
            number to id
        }.toList()

    internal fun parseAnimeServers(html: String): List<AnimeServer> =
        ANIME_SERVER_TAG_RE.findAll(html).mapNotNull { match ->
            val tag = match.value
            val url = decodeAnimeHash(ANIME_SERVER_HASH_ATTR.find(tag)?.groupValues?.get(1).orEmpty())
                ?: return@mapNotNull null
            AnimeServer(
                ANIME_SERVER_NAME_ATTR.find(tag)?.groupValues?.get(1)?.trim().orEmpty(),
                ANIME_SERVER_TYPE_ATTR.find(tag)?.groupValues?.get(1)?.trim().orEmpty(),
                url,
            )
        }.toList()

    internal fun decodeAnimeHash(hash: String): String? = try {
        String(java.util.Base64.getDecoder().decode(hash.trim()), Charsets.UTF_8)
            .takeIf { it.startsWith("http") }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        null
    }

    internal fun animePlayerBlob(html: String): String? =
        ANIME_BLOB_RE.find(html)?.groupValues?.get(1)

    internal fun xorDecode(blob: String, key: String = ANIME_OBF_KEY): String? = try {
        if (key.isEmpty()) null else {
            val raw = java.util.Base64.getDecoder().decode(blob.trim())
            String(xor(raw, key), Charsets.UTF_8)
        }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        null
    }

    internal fun xorEncode(json: String, key: String = ANIME_OBF_KEY): String =
        java.util.Base64.getEncoder().encodeToString(xor(json.toByteArray(Charsets.UTF_8), key))

    internal fun xor(raw: ByteArray, key: String): ByteArray =
        ByteArray(raw.size) { i -> (raw[i].toInt() xor key[i % key.length].code).toByte() }

    internal fun animePlayerConfig(blob: String): org.json.JSONObject? = try {
        xorDecode(blob)?.let { org.json.JSONObject(it) }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        null
    }

    internal suspend fun searchAnimeRows(keyword: String): List<AnimeRow> = try {
        parseAnimeRows(
            app.get(
                "$ANIME_INDEX/search?keyword=${java.net.URLEncoder.encode(keyword, "UTF-8")}",
                timeout = 15, headers = animeHeaders("$ANIME_INDEX/"),
            ).text,
        )
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        Log.w("IndStream", "anime index search failed: ${e.message}")
        emptyList()
    }

    internal suspend fun animeEpisodeList(animeId: String): List<Pair<Int, String>> = try {
        parseAnimeEpisodes(
            org.json.JSONObject(
                app.get(
                    "$ANIME_INDEX/api/theme/episode/list/$animeId",
                    timeout = 15, headers = animeAjaxHeaders("$ANIME_INDEX/"),
                ).text,
            ).optString("html"),
        )
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        Log.w("IndStream", "anime index episode list failed: ${e.message}")
        emptyList()
    }

    internal suspend fun animeServerList(episodeId: String): List<AnimeServer> = try {
        parseAnimeServers(
            org.json.JSONObject(
                app.get(
                    "$ANIME_INDEX/api/theme/episode/servers?episodeId=$episodeId",
                    timeout = 15, headers = animeAjaxHeaders("$ANIME_INDEX/"),
                ).text,
            ).optString("html"),
        )
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        Log.w("IndStream", "anime index server list failed: ${e.message}")
        emptyList()
    }

    internal suspend fun animeStreamConfig(streamUrl: String): org.json.JSONObject? = try {
        animePlayerBlob(
            app.get(
                streamUrl,
                timeout = 15,
                headers = mapOf("User-Agent" to HttpKit.userAgent, "Referer" to ANIME_EMBED_REFERER),
            ).text,
        )?.let(::animePlayerConfig)
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (e: Exception) {
        Log.w("IndStream", "anime index player failed: ${e.message}")
        null
    }

    internal suspend fun resolveAnimeWorld(
        spec: ServerSpec, tmdbId: Int, type: String, season: Int, episode: Int,
    ): List<RawStream> {
        val meta = TmdbService.fetchMeta(tmdbId, type)
            ?: throw CleanMissException("no TMDB meta for $tmdbId")
        val title = meta.name ?: throw CleanMissException("no title for tmdb=$tmdbId")
        val year = meta.year?.take(4)?.toIntOrNull()
        val movie = type == "movie"
        val hits = searchAnimeCards(title)
        if (hits.isEmpty()) throw CleanMissException("no search hits for '$title'")
        val hit = pickAnimeCard(hits, title, year, movie)
            ?: throw CleanMissException("no title match for '$title' in ${hits.size} rows")
        val seriesHtml = fetchAnimePage(hit.url)
            ?: throw CleanMissException("page fetch failed: ${hit.url.take(90)}")

        val pageUrl: String
        if (movie) {
            pageUrl = hit.url
        } else {
            val post = animePostId(seriesHtml)
                ?: throw CleanMissException("no post id on ${hit.url.take(90)}")
            pageUrl = findAnimeEpisode(seriesHtml, season, episode) { seasonNumber ->
                animeSeasonHtml(post, seasonNumber)
            } ?: throw CleanMissException("episode S${season}E$episode missing on '${hit.title}'")
        }
        val pageHtml = if (pageUrl == hit.url) seriesHtml else fetchAnimePage(pageUrl)
            ?: throw CleanMissException("episode fetch failed: ${pageUrl.take(90)}")
        val out = ArrayList<RawStream>()
        val abyssLinks = animeAbyssLinks(pageHtml)
        val abyssStreams = coroutineScope {
            val gate = Semaphore(5)
            abyssLinks.map { link ->
                async {
                    gate.withPermit { animeAbyssStream(spec, link, title) }
                }
            }.awaitAll().flatten()
        }
        out += abyssStreams
        animeRavokStream(spec, pageHtml, title)?.let { out += it }
        val playerId = animePlayerId(pageHtml)
        if (playerId != null) {
            val masterUrl = animePlayerStream(playerId)
            if (masterUrl != null) {
                val playReferer = "$ANIME_PLAYER/"
                val (label, height) = probeAudioHeight(masterUrl, playReferer)
                if (height !in 1 until Config.MIN_HEIGHT) {
                    out += RawStream(
                        serverId = spec.id, serverName = spec.name,
                        url = masterUrl, isM3u8 = true,
                        referer = playReferer,
                        qualityHint = height,
                        audioPriority = animeAudioPriority(label),
                        audioLabel = label,
                        extraHeaders = mapOf(
                            "Referer" to playReferer,
                            "Origin" to playReferer.trimEnd('/'),
                        ),
                        requiresBridge = true,
                    )
                }
            }
        }
        if (out.isEmpty()) throw CleanMissException("no playable server on ${pageUrl.take(90)}")
        return out.distinctBy { it.url }
    }

    internal suspend fun animeAbyssStream(
        spec: ServerSpec,
        link: AnimeAbyssLink,
        title: String,
    ): List<RawStream> {
        val resolved = AbyssProxy.resolveAll(link.url)
        if (resolved.isEmpty()) return emptyList()
        val linkAudio = LinkNaming.languageLabel(link.language)
        return resolved.mapNotNull { stream ->
            if (stream.height in 1 until Config.MIN_HEIGHT) return@mapNotNull null
            val audio = linkAudio.ifBlank { LinkNaming.languageLabel(stream.audioLabel) }
            RawStream(
                serverId = spec.id, serverName = "${spec.name} Abyss",
                url = stream.url, isM3u8 = false,
                qualityHint = stream.height,
                audioPriority = animeAudioPriority(audio),
                audioLabel = audio,
                mediaLabel = title,
                verified = true,
            )
        }
    }

    internal suspend fun animeRavokStream(
        spec: ServerSpec,
        pageHtml: String,
        title: String,
    ): RawStream? {
        val playerId = animeRavokId(pageHtml) ?: return null
        val masterUrl = resolvePlayerApi(RAVOK_PLAYER, playerId, "$RAVOK_PLAYER/") ?: return null
        val (label, height) = probeAudioHeight(masterUrl, "$RAVOK_PLAYER/")
        if (height in 1 until Config.MIN_HEIGHT) return null
        return RawStream(
            serverId = spec.id, serverName = "${spec.name} playX",
            url = masterUrl, isM3u8 = true,
            referer = "$RAVOK_PLAYER/",
            qualityHint = height,
            audioPriority = animeAudioPriority(label),
            audioLabel = label,
            mediaLabel = title,
            extraHeaders = mapOf(
                "Referer" to "$RAVOK_PLAYER/",
                "Origin" to RAVOK_PLAYER,
            ),
            requiresBridge = true,
        )
    }

    internal fun animeAudioPriority(label: String): Int = when {
        label.contains("Hindi", ignoreCase = true) -> 4
        label.contains("English", ignoreCase = true) -> 3
        label.contains("Japanese", ignoreCase = true) -> 2
        else -> 1
    }

    internal suspend fun resolveHiAnime(
        spec: ServerSpec, tmdbId: Int, type: String, season: Int, episode: Int,
    ): List<RawStream> {
        val meta = TmdbService.fetchMeta(tmdbId, type)
            ?: throw CleanMissException("no TMDB meta for $tmdbId")
        val title = meta.name ?: throw CleanMissException("no title for tmdb=$tmdbId")
        val movie = type == "movie"
        val hits = searchAnimeRows(title)
        if (hits.isEmpty()) throw CleanMissException("no search hits for '$title'")
        val hit = pickAnimeRow(hits, title, movie)
            ?: throw CleanMissException("no title match for '$title' in ${hits.size} rows")
        val eps = animeEpisodeList(hit.id)
        if (eps.isEmpty()) throw CleanMissException("no episodes for '${hit.title}'")
        val want = if (movie) eps.first().first else absoluteEpisode(tmdbId, season, episode)
        val ep = eps.firstOrNull { it.first == want }
            ?: throw CleanMissException("episode $want missing on '${hit.title}' (${eps.size} listed)")
        val servers = animeServerList(ep.second)
            .filter { it.name.equals(ANIME_EMBED, ignoreCase = true) }
        if (servers.isEmpty()) throw CleanMissException("no embed server for ep ${ep.second}")
        val out = mutableListOf<RawStream>()
        for (s in servers) {
            val cfg = animeStreamConfig(s.url) ?: continue
            val src = cfg.optString("src").takeIf { it.isNotBlank() } ?: continue
            val dub = s.type.equals("dub", ignoreCase = true)

            out += withJsonSubtitles(listOf(RawStream(
                serverId = spec.id, serverName = spec.name,
                url = src, isM3u8 = src.contains(".m3u8", true),
                referer = ANIME_EMBED_REFERER,
                audioPriority = if (dub) 1 else 2,
                audioLabel = "",
                extraHeaders = mapOf(
                    "Referer" to ANIME_EMBED_REFERER,
                    "User-Agent" to HttpKit.userAgent,
                ),
            )), cfg, ANIME_EMBED_REFERER)
        }
        if (out.isEmpty()) throw CleanMissException("player config carried no source for '${hit.title}' ep ${ep.first}")
        return out.distinctBy { it.url }
    }

    internal suspend fun absoluteEpisode(tmdbId: Int, season: Int, episode: Int): Int {
        if (season <= 1) return episode.coerceAtLeast(1)
        val prior = TmdbService.fetchSeasons(tmdbId, (1 until season).toList())
        val counted = prior.count { it.seasonNumber < season && it.episodeNumber > 0 }
        return if (counted > 0) counted + episode else episode
    }
}
