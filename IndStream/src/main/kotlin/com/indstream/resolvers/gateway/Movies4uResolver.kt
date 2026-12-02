package com.indstream.resolvers.gateway

import com.indstream.CleanMissException
import com.indstream.Domains
import com.indstream.LinkNaming
import com.indstream.RawStream
import com.indstream.ServerSpec
import com.indstream.TitleMatch
import com.indstream.kit.GatewayKit
import com.indstream.kit.catching
import com.indstream.kit.fetchText
import com.indstream.kit.firstSuccessParallel
import com.indstream.resolvers.ProviderResolver
import com.indstream.resolvers.ResolveContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object Movies4uResolver : ProviderResolver {
    override val id = "movies4u"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "movies4u lookup files"
    override val missMessage = "movies4u returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        if (type != "movie" && (season <= 0 || episode <= 0)) {
            throw CleanMissException("tv request without season/episode")
        }
        return withTimeoutOrNull(20_000L) {
            val (title, year) = GatewayKit.titleYear(tmdbId, type)
            fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
            val bases = (listOfNotNull(Domains.base("movies4u")) +
                listOf("https://new9.movies4u.garden", "https://new8.movies4u.garden"))
                .map { it.trimEnd('/') }
                .filter { it.contains("movies4u", ignoreCase = true) }
                .distinct()
            val searchKey = "movies4u|$tmdbId|$type"
            var base = GatewayKit.cachedSearchBase("movies4u").orEmpty()
            var hits = if (base.isNotBlank()) GatewayKit.cachedSearchHits(searchKey).orEmpty() else emptyList()
            if (hits.isEmpty()) {
                val probe = withTimeoutOrNull(12_000L) {
                    coroutineScope {
                        bases.map { candidate -> async {
                            candidate to fetchText(
                                "$candidate/lookup.php?q=${enc(title)}", candidate, timeoutSec = 8,
                                headers = mapOf("Accept" to "application/json"),
                            )
                        } }.awaitAll()
                            .firstOrNull { (candidate, json) ->
                                json?.let { m4uSearchHits(it, candidate).isNotEmpty() } == true
                            }
                    }
                }
                if (probe == null) throw CleanMissException("no search hits")
                base = probe.first
                hits = m4uSearchHits(probe.second.orEmpty(), base)
                if (hits.isEmpty()) throw CleanMissException("no search hits")
                GatewayKit.rememberSearchBase("movies4u", base)
                GatewayKit.rememberSearchHits(searchKey, hits)
            }
            val posts = GatewayKit.rankedPosts(hits, title, year)
            if (posts.isEmpty()) throw CleanMissException("no match")
            val expectedYear = year?.toIntOrNull()
            val result = firstSuccessParallel(posts, limit = 3) { postUrl ->
                m4uTryPost(spec, base, postUrl, hits, expectedYear, type, season, episode)
            }
            result ?: throw CleanMissException("no file links")
        } ?: throw CleanMissException("timeout")
    }

    internal suspend fun m4uTryPost(
        spec: ServerSpec,
        base: String,
        postUrl: String,
        hits: List<Pair<String, String>>,
        expectedYear: Int?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream>? {
        val post = fetchText(postUrl, base, timeoutSec = 10) ?: return null
        val postTitle = (GatewayKit.HTML_TITLE.find(post)?.groupValues?.get(1)?.trim().orEmpty())
            .ifBlank { hits.firstOrNull { it.first == postUrl }?.second.orEmpty() }
        val postYear = TitleMatch.parseYear(postTitle)
        if (!postYearMatches(expectedYear, postYear, type)) return null
        val groups = m4uGroups(post, postUrl).filter {
            val height = GatewayKit.releaseHeightOf(it.heading)
            height <= 0 || height >= 720
        }
        if (groups.isEmpty()) return null
        val postAudio = LinkNaming.languageLabel(postTitle, includeCodes = false)
        val out = mutableListOf<RawStream>()
        val linksPageCache = mutableMapOf<String, List<FileGroup>>()
        if (type == "movie") {
            for (group in groups.sortedByDescending { GatewayKit.releaseHeightOf(it.heading) }.take(3)) {
                val audio = groupAudioLabel(group.heading, postAudio)
                val size = GatewayKit.normalizeSizeToken(group.heading)
                val direct = group.links.filter { GatewayKit.HUB_GATEWAY_HOST_ALT.containsMatchIn(it) }
                val targets = if (direct.isNotEmpty()) {
                    listOf(direct)
                } else {
                    val linksPageUrl = group.links.firstOrNull() ?: continue
                    // Every quality on a movie post points at the same links page; fetch once.
                    val fileGroups = linksPageCache[linksPageUrl] ?: m4uGroups(
                        fetchText(linksPageUrl, postUrl, timeoutSec = 10) ?: continue,
                        linksPageUrl,
                    ).also { linksPageCache[linksPageUrl] = it }
                    val height = GatewayKit.releaseHeightOf(group.heading)
                    val exact = fileGroups.firstOrNull {
                        size.isNotBlank() && GatewayKit.normalizeSizeToken(it.heading) == size
                    }
                    val target = exact
                        ?: fileGroups.filter { GatewayKit.releaseHeightOf(it.heading) == height }.firstOrNull()
                        ?: fileGroups.sortedByDescending { GatewayKit.releaseHeightOf(it.heading) }.firstOrNull()
                        ?: continue
                    listOf(target.links)
                }
                for (links in targets) {
                    out += fileLinksFor(spec, links, postUrl, audio, group.heading, size)
                }
                if (out.size >= GatewayKit.MAX_FILE_LINKS) break
            }
        } else {
            val chosenList = groups.filter { GatewayKit.seasonPackMatches(it.heading, season) }
                .sortedByDescending { GatewayKit.releaseHeightOf(it.heading) }
                .take(3)
            for (chosen in chosenList) {
                val audio = groupAudioLabel(chosen.heading, postAudio)
                val size = GatewayKit.normalizeSizeToken(chosen.heading)
                val direct = chosen.links.filter { GatewayKit.HUB_GATEWAY_HOST_ALT.containsMatchIn(it) }
                if (direct.isNotEmpty()) {
                    out += fileLinksFor(spec, direct, postUrl, audio, chosen.heading, size)
                } else {
                    val episodeUrl = chosen.links.firstOrNull()
                    val episodePage = episodeUrl?.let { fetchText(it, postUrl, timeoutSec = 10) }
                    if (episodeUrl != null && episodePage != null) {
                        val epGroups = m4uGroups(episodePage, episodeUrl)
                        val targets = epGroups.filter { m4uEpisodeOf(it.heading) == episode }
                            .ifEmpty { epGroups.filter { m4uEpisodeOf(it.heading) == null } }
                        for (target in targets) {
                            out += fileLinksFor(spec, target.links, postUrl, audio, chosen.heading, size)
                            if (out.size >= GatewayKit.MAX_FILE_LINKS) break
                        }
                    }
                }
                if (out.size >= GatewayKit.MAX_FILE_LINKS) break
            }
        }
        return GatewayKit.pruneDeadStreams(out).takeIf { it.isNotEmpty() }
    }

    internal fun postYearMatches(expectedYear: Int?, candidateYear: Int?, type: String): Boolean {
        if (expectedYear == null || candidateYear == null) return true
        if (type == "movie") return expectedYear == candidateYear
        return candidateYear >= expectedYear
    }

    internal data class FileGroup(val heading: String, val links: List<String>)

    /** Splits a download page into "heading -> file host links" groups (h4/h5 followed by a buttons div). */
    internal fun m4uGroups(html: String, base: String): List<FileGroup> {
        val doc = Jsoup.parse(html, base)
        val out = mutableListOf<FileGroup>()
        for (heading in doc.select("h4, h5")) {
            val box = heading.nextElementSibling() ?: continue
            if (!box.hasClass("downloads-btns-div")) continue
            val links = box.select("a[href]").map { it.attr("abs:href").trim() }
                .filter { it.startsWith("http") }
                .distinct()
            if (links.isEmpty()) continue
            out += FileGroup(heading.text().trim(), links)
        }
        return out
    }

    internal fun m4uSearchHits(json: String, base: String): List<Pair<String, String>> {
        val root = catching { org.json.JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("hits") ?: return emptyList()
        val out = ArrayList<Pair<String, String>>(arr.length())
        for (i in 0 until arr.length()) {
            val hit = arr.optJSONObject(i) ?: continue
            val title = hit.optString("post_title").trim()
            val permalink = hit.optString("permalink").replace("\\/", "/").trim()
            if (title.isBlank() || permalink.isBlank()) continue
            val url = if (permalink.startsWith("http")) permalink
            else base.trimEnd('/') + "/" + permalink.trimStart('/')
            out += url to title
        }
        return out
    }

    /** Episode number from headings such as "-:Episodes: 4:-" or "S02E04". */
    internal fun m4uEpisodeOf(heading: String): Int? {
        Regex("""(?i)episodes?[\s._:\-]*0?(\d{1,4})""").find(heading)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("""(?i)\bS\d{1,2}[\s._-]*E0?(\d{1,3})\b""").find(heading)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("""(?i)\bE(?:P|PISODE)?[\s._-]*0?(\d{1,3})\b""").find(heading)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        return null
    }

    // Prefer the post's concrete language list when the heading only signals multi audio.
    internal fun groupAudioLabel(heading: String, postAudio: String): String {
        val headingAudio = LinkNaming.languageLabel(heading, includeCodes = false)
        val richerPost = LinkNaming.languageNames(postAudio).size > LinkNaming.languageNames(headingAudio).size
        return if (richerPost && (headingAudio.isBlank() || LinkNaming.hasMultiMarker(heading)))
            postAudio else headingAudio.ifBlank { postAudio }
    }

    internal suspend fun fileLinksFor(
        spec: ServerSpec,
        links: List<String>,
        referer: String,
        audio: String,
        qualityLabel: String,
        size: String,
        limit: Int = GatewayKit.MAX_FILE_LINKS,
    ): List<RawStream> {
        val out = mutableListOf<RawStream>()
        val gateways = links.filter { GatewayKit.HUB_GATEWAY_HOST_ALT.containsMatchIn(it) }
        for (gateway in gateways) {
            val files = GatewayKit.hubDriveFiles(gateway, referer)
            for ((url, q, fileLang) in files) {
                val qText = q.ifBlank { GatewayKit.HUB_QUALITY.find(qualityLabel)?.value ?: qualityLabel }
                val fileAudio = LinkNaming.languageLabel(fileLang)
                val label = LinkNaming.richerLanguageLabel(fileAudio, audio)
                out += RawStream(
                    spec.id,
                    listOf(spec.name, GatewayKit.qualityText(qText.ifBlank { qualityLabel }))
                        .filter { it.isNotBlank() }.joinToString(" "),
                    url,
                    url.contains(".m3u8", ignoreCase = true),
                    GatewayKit.ORIGIN.find(gateway)?.value ?: spec.referer,
                    GatewayKit.releaseHeightOf(qText.ifBlank { qualityLabel }),
                    audioPriority = when {
                        label.contains(',') || label == "Multi" -> 2
                        label.startsWith("Hindi") -> 4
                        else -> 1
                    },
                    audioLabel = label,
                    sizeLabel = size,
                    mediaLabel = qualityLabel,
                )
                if (out.size >= limit) return out
            }
        }
        return out
    }
}
