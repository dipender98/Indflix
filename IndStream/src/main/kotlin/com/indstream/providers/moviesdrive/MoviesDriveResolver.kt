package com.indstream.providers.moviesdrive

import com.indstream.Config
import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.util.GatewayKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.htmlLooksLikeChallenge
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

object MoviesDriveResolver : ProviderResolver {
    override val id = "moviesdrive"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "recover search files"
    override val missMessage = "recover search returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val (title, year) = GatewayKit.titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        val cacheKey = "$FAMILY|$tmdbId|$type"
        val cachedBase = GatewayKit.cachedSearchBase(FAMILY).orEmpty()
        val cachedHits = if (cachedBase.isNotBlank()) GatewayKit.cachedSearchHits(cacheKey).orEmpty() else emptyList()
        val (base, allHits) = if (cachedHits.isNotEmpty()) {
            cachedBase to cachedHits
        } else {
            val (foundBase, search) = searchSite(title, year, enc(title))
                ?: throw CleanMissException("no search answer")
            val hits = GatewayKit.posterHits(search, foundBase)
            GatewayKit.rememberSearchBase(FAMILY, foundBase)
            GatewayKit.rememberSearchHits(cacheKey, hits)
            foundBase to hits
        }
        val eligible = if (type == "tv" && season > 0) {
            allHits.filter { val range = seasonRangeOf(it.second); range == null || season in range }
        } else allHits
        val posts = GatewayKit.rankedHits(eligible, title, year, limit = 4)
        if (posts.isEmpty()) throw CleanMissException("no match")
        val episodeTag = if (type == "tv" && season > 0 && episode > 0) {
            "S${season.toString().padStart(2, '0')}E${episode.toString().padStart(2, '0')}"
        } else {
            ""
        }
        val out = mutableListOf<RawStream>()
        val archiveRe = Regex("""mdrive\.lol/archive""", RegexOption.IGNORE_CASE)
        for (postUrl in posts) {
            val post = fetchText(postUrl, base) ?: continue
            val links = GatewayKit.episodeOrSeason(
                GatewayKit.headingAnchorHits(post, postUrl, Regex("""mdrive\.lol/archive|search-recover""", RegexOption.IGNORE_CASE)),
                { "${it.second} ${it.first}" }, type, season, episode,
            ).filter { !belowFloor(it.second) }
            val language = GatewayKit.releaseLanguageOf(post)
            val archiveLinks = links.filter { archiveRe.containsMatchIn(it.first) }
                .sortedByDescending { GatewayKit.releaseHeightOf(it.second) }
                .take(3)
            for ((href, label) in archiveLinks) {
                val archive = fetchText(href, postUrl) ?: continue
                val hosts = GatewayKit.fileHostLinks(archive, href)
                out += GatewayKit.hostStreams(spec, hosts, label, href, language, GatewayKit.normalizeSizeToken(label))
                if (floorPassed(out).size >= 6) break
            }
            val archiveReady = floorPassed(out)
            if (archiveReady.isNotEmpty()) return archiveReady.distinctBy { it.url }
            for ((href, label) in links.filter { !archiveRe.containsMatchIn(it.first) }.take(6)) {
                val token = Regex("""from_ac=([^&]+)""").find(href)?.groupValues?.get(1) ?: continue
                val apiBase = GatewayKit.ORIGIN.find(href)?.value
                    ?: Domains.base("hubcloud") ?: "https://hubcloud.ist"
                val quality = GatewayKit.qualityText(label)
                val queries = listOf(
                    listOfNotNull(title, year, episodeTag, quality).joinToString(" ").trim(),
                    listOfNotNull(title, year, episodeTag).joinToString(" ").trim(),
                    listOfNotNull(title, year, quality).joinToString(" ").trim(),
                    listOfNotNull(title, year).joinToString(" ").trim(),
                    title,
                ).filter { it.isNotBlank() }.distinct()
                for (query in queries) {
                    val api = "$apiBase/drive/search-recover.php?api=search&q=${enc(query)}&page=1&from_ac=${enc(token)}"
                    val json = fetchText(api, base, headers = mapOf("Accept" to "application/json")) ?: continue
                    val arr = catching { org.json.JSONObject(json).optJSONArray("hits") }.getOrNull() ?: continue
                    var added = 0
                    for (i in 0 until arr.length()) {
                        val hit = arr.optJSONObject(i) ?: continue
                        val file = hit.optString("file_name")
                        if (!fileNameMatches(title, year, file)) continue
                        val fileQuality = GatewayKit.qualityText(file)
                        if (quality.isNotBlank() && fileQuality.isNotBlank() &&
                            GatewayKit.releaseHeightOf(quality) > 0 && GatewayKit.releaseHeightOf(fileQuality) != GatewayKit.releaseHeightOf(quality)
                        ) continue
                        if (belowFloor(file)) continue
                        val url = hit.optString("url")
                        if (!url.startsWith("http")) continue
                        val hosts = GatewayKit.hubDriveFiles(url, postUrl).map { (u, q, fileLang) ->
                            u to listOf(q, fileLang).filter { it.isNotBlank() }.joinToString(" ")
                        }
                        out += GatewayKit.hostStreams(
                            spec, hosts, label.ifBlank { file }, postUrl,
                            GatewayKit.releaseLanguageOf(file).ifBlank { language }, GatewayKit.normalizeSizeToken(label),
                        )
                        added++
                        if (added >= 2) break
                    }
                    if (out.isNotEmpty()) break
                }
                val ready = floorPassed(out)
                if (ready.isNotEmpty()) return ready.distinctBy { it.url }
            }
        }
        throw CleanMissException("no file links")
    }

    private suspend fun searchSite(title: String, year: String?, query: String): Pair<String, String>? {
        val candidates = (listOfNotNull(
            GatewayKit.cachedSearchBase(FAMILY),
            Domains.base(FAMILY),
        ) + SEED_BASES).distinct()
        val probed = coroutineScope {
            candidates.map { candidate ->
                async { candidate to fetchText("$candidate/search/$query/", candidate, timeoutSec = 7) }
            }.awaitAll()
        }
        var fallback: Pair<String, String>? = null
        for ((candidate, html) in probed) {
            if (html.isNullOrBlank() || htmlLooksLikeChallenge(html)) continue
            if (fallback == null) fallback = candidate to html
            val hits = GatewayKit.posterHits(html, candidate)
            if (hits.isEmpty() || !html.contains("poster-card", ignoreCase = true)) continue
            if (GatewayKit.rankedHits(hits, title, year, limit = 1).isEmpty()) continue
            GatewayKit.rememberSearchBase(FAMILY, candidate)
            return candidate to html
        }
        return fallback
    }

    internal fun seasonRangeOf(text: String): IntRange? {
        val match = SEASON_RANGE_RE.find(text) ?: return null
        val first = match.groupValues[1].toIntOrNull() ?: return null
        val last = match.groupValues[2].toIntOrNull() ?: first
        return first..last
    }

    private fun belowFloor(text: String): Boolean =
        GatewayKit.releaseHeightOf(text).let { it in 1 until Config.MIN_HEIGHT }

    private fun floorPassed(streams: List<RawStream>): List<RawStream> =
        streams.filter { it.qualityHint <= 0 || it.qualityHint >= Config.MIN_HEIGHT }

    internal fun fileNameMatches(title: String, year: String?, file: String): Boolean {
        val normalized = TitleMatch.normalizeTitle(file)
        val tokens = TitleMatch.normalizeTitle(title).split(" ").filter { it.length > 2 }
        if (tokens.isEmpty() || !tokens.all { normalized.contains(it) }) return false
        val expected = year?.toIntOrNull() ?: return true
        val actual = TitleMatch.parseYear(file) ?: return true
        return TitleMatch.yearMatches(expected, actual, tolerance = 1)
    }

    private const val FAMILY = "moviesdrive"

    private val SEED_BASES = listOf(
        "https://new6.moviesdrive.cyou",
        "https://new5.moviesdrive.cyou",
        "https://new4.moviesdrive.cyou",
        "https://new3.moviesdrive.cyou",
        "https://new2.moviesdrive.cyou",
    )

    private val SEASON_RANGE_RE = Regex("""(?i)\bseason\s*0*(\d{1,2})(?:\s*[-–—]\s*0*(\d{1,2}))?""")
}
