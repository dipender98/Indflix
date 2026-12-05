package com.indstream.providers.moviesdrive

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.util.GatewayKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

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
        val base = Domains.base("moviesdrive") ?: "https://new2.moviesdrive.cyou"
        val search = fetchText("$base/search/${enc(title)}/", base)
            ?: throw CleanMissException("no search answer")
        val posts = GatewayKit.rankedHits(GatewayKit.posterHits(search, base), title, year)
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
            ).take(6)
            val language = GatewayKit.releaseLanguageOf(post)
            for ((href, label) in links) {
                if (archiveRe.containsMatchIn(href)) {
                    val archive = fetchText(href, postUrl) ?: continue
                    val hosts = GatewayKit.fileHostLinks(archive, href)
                    out += GatewayKit.hostStreams(spec, hosts, label, href, language, GatewayKit.normalizeSizeToken(label))
                    if (out.isNotEmpty()) return out.distinctBy { it.url }
                    continue
                }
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
                if (out.isNotEmpty()) return out.distinctBy { it.url }
            }
        }
        throw CleanMissException("no file links")
    }

    internal fun fileNameMatches(title: String, year: String?, file: String): Boolean {
        val normalized = TitleMatch.normalizeTitle(file)
        val tokens = TitleMatch.normalizeTitle(title).split(" ").filter { it.length > 2 }
        if (tokens.isEmpty() || !tokens.all { normalized.contains(it) }) return false
        val expected = year?.toIntOrNull() ?: return true
        val actual = TitleMatch.parseYear(file) ?: return true
        return TitleMatch.yearMatches(expected, actual, tolerance = 1)
    }
}
