package com.indstream.providers.fsl

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.catalog.TmdbService
import com.indstream.util.GatewayKit
import com.indstream.util.catching
import com.indstream.util.okHeaders
import com.indstream.util.relUrl
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object FslResolver : ProviderResolver {
    override val id = "fsl"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "fast file links"
    override val missMessage = "fast file family returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val meta = try {
            TmdbService.fetchMeta(tmdbId, type)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            null
        }
        val title = meta?.name?.takeIf { it.isNotBlank() }
            ?: throw CleanMissException("no title for tmdb=$tmdbId")
        val year = meta.year?.take(4)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val out = mutableListOf<RawStream>()
        val seen = HashSet<String>()
        for ((family, seed, bootstrap) in fslSeeds()) {
            val base = fslBase(family, seed, bootstrap) ?: continue
            val json = fslGet("$base/ts-search.php?q=${enc(title)}&page=1", 8)?.first ?: continue
            val hits = fslSearchHits(json)
            if (hits.isEmpty()) continue
            val ranked = hits.map { it to TitleMatch.titleDistance(title, it.second) }
                .sortedByDescending { it.second }
                .filter { (hit, _) ->
                    year == null || TitleMatch.yearMatches(year.toIntOrNull(), TitleMatch.parseYear(hit.second))
                }
                .take(2)
            for ((hitPair, _) in ranked) {
                val permalink = relUrl(base, hitPair.first)
                val post = fslGet(permalink, 10)?.first ?: continue
                val groups = GatewayKit.episodeOrSeason(
                    fslGroups(post), { it.heading }, type, season, episode,
                ).sortedByDescending { GatewayKit.releaseHeightOf(it.heading) }
                for (group in groups.take(4)) {
                    val size = headingSizeOf(group.heading)
                    val priorityLang = GatewayKit.releaseLanguageOf(group.heading)
                    val lang = LinkNaming.languageLabel(group.heading).ifBlank { priorityLang }
                    val priority = when (priorityLang) {
                        "Hindi" -> 4
                        "Multi" -> 2
                        else -> 1
                    }
                    val qText = GatewayKit.HUB_QUALITY.find(group.heading)?.value.orEmpty()
                    var perGroup = 0
                    for (gateway in group.gateways) {
                        val cloudLinks = if (gateway.contains("vcloud.", ignoreCase = true)) {
                            listOf(gateway)
                        } else {
                            val expanded = fslGet(gateway, 15)?.first ?: continue
                            gatewayLinksOf(expanded).cloud
                        }
                        for (vcloud in episodeFirstOrder(cloudLinks, type, season, episode)) {
                            for ((url, sourceLabel) in vcloudR2Links(vcloud, gateway, type, season, episode)) {
                                if (!seen.add(url)) continue
                                val serverName = listOf(fslServerLabel(sourceLabel, spec.name), qText)
                                    .filter { it.isNotBlank() }.joinToString(" ")
                                out += RawStream(
                                    spec.id, serverName, url,
                                    url.contains(".m3u8", ignoreCase = true),
                                    GatewayKit.ORIGIN.find(url)?.value,
                                    GatewayKit.releaseHeightOf(qText.ifBlank { group.heading }),
                                    audioPriority = priority, audioLabel = lang,
                                    sizeLabel = size,
                                    mediaLabel = group.heading,
                                )
                                perGroup++
                                if (perGroup >= 3) break
                            }
                            if (perGroup >= 3) break
                        }
                        if (perGroup >= 3) break
                    }
                    if (out.size >= GatewayKit.MAX_FILE_LINKS) break
                }
                if (out.isNotEmpty()) break
            }
            if (out.isNotEmpty()) break
        }
        if (out.isEmpty()) throw CleanMissException("no fast file links")
        return out
    }

    private val FSL_SEEDS = listOf(
        Triple("vegamovies", "https://vegamovies.latino", "https://new1.vegamovies.lease"),
        Triple("rogmovies", "https://rogmovies.beauty", "https://rogmovies.one"),
    )

    internal suspend fun fslSeeds(): List<Triple<String, String, String?>> {
        val remote = listOf("vegamovies", "rogmovies").mapNotNull { key ->
            Domains.base(key)?.let { Triple(key, it, null) }
        }
        return (remote + FSL_SEEDS).distinctBy { it.first }
    }
    private const val FSL_LANDING_PROBE = "/?re=vg&t=2"
    private val fslBaseCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    internal fun fslIsLanding(html: String): Boolean =
        html.contains("qikly.pro/host") || html.contains("id=\"stx\"")

    private fun fslDomainPick(html: String, family: String): String? =
        Regex("""https?://[a-z0-9.\-]*$family\.[a-z]{2,10}""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.value.lowercase() }
            .filterNot { it.contains("apk") || it.endsWith(".cfd") }
            .groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key

    private suspend fun fslGet(url: String, timeoutSec: Long = 12): Pair<String, String>? {
        val res = withTimeoutOrNull(timeoutSec * 1000L) {
            catching { app.get(url, timeout = timeoutSec, headers = okHeaders(url)) }.getOrNull()
        } ?: return null
        return res.text to res.url
    }

    private suspend fun fslLive(seed: String, bootstrap: String?): Pair<String, String>? {
        val (html0, url0) = fslGet(seed, 10)
            ?: (bootstrap?.let { fslGet(it, 10) } ?: return null)
        if (!fslIsLanding(html0)) return html0 to url0
        val origin = GatewayKit.ORIGIN.find(url0)?.value ?: return null
        val probed = fslGet(origin + FSL_LANDING_PROBE, 12) ?: return null
        return if (fslIsLanding(probed.first)) null else probed
    }

    internal suspend fun fslBase(family: String, seed: String, bootstrap: String?): String? {
        fslBaseCache[family]?.let { (cached, at) ->
            if (System.currentTimeMillis() - at < 30 * 60_000L) return cached
        }
        val live = fslLive(seed, bootstrap)
        val liveBase = live?.let { (html, url) ->
            val origin = GatewayKit.ORIGIN.find(url)?.value ?: url
            fslDomainPick(html, family) ?: origin
        } ?: return null
        fslBaseCache[family] = liveBase to System.currentTimeMillis()
        return liveBase
    }

    internal fun fslSearchHits(json: String): List<Pair<String, String>> {
        val root = catching { org.json.JSONObject(json) }.getOrNull() ?: return emptyList()
        val hits = root.optJSONArray("hits") ?: return emptyList()
        return (0 until hits.length()).mapNotNull { i ->
            val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: return@mapNotNull null
            val permalink = doc.optString("permalink").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            permalink to doc.optString("post_title")
        }.filter { it.second.isNotBlank() }
    }

    internal data class FslGroup(val heading: String, val gateways: List<String>)

    private val FSL_GATEWAY_LINK = Regex(
        """https?://[a-z0-9.\-]*(?:nexdrive|gdflix|filepress|vcloud)\.[a-z]{2,10}/[^\s"'<>\\]+""",
        RegexOption.IGNORE_CASE,
    )

    internal fun fslGroups(html: String): List<FslGroup> {
        val doc = Jsoup.parse(html)
        val entry = doc.selectFirst("div.entry-content, article, main") ?: doc.body()
        val groups = ArrayList<FslGroup>()
        var heading = ""
        var anchors = ArrayList<String>()
        fun close() {
            if (anchors.isNotEmpty() && heading.isNotBlank()) groups += FslGroup(heading, anchors.distinct())
            anchors = ArrayList()
        }
        for (el in entry.getAllElements()) {
            when {
                el.tagName().matches(GatewayKit.HEADING_TAG) -> {
                    val t = el.text().trim()
                    if (t.isNotBlank() && t.length < 220) {
                        if (anchors.isNotEmpty()) close()
                        heading = if (downloadHeadingShaped(t)) t else ""
                    }
                }
                el.tagName() == "a" -> {
                    val href = el.attr("abs:href")
                    if (FSL_GATEWAY_LINK.containsMatchIn(href)) {
                        anchors += if (href.contains("vcloud.", ignoreCase = true)) href else href.trimEnd('/') + "/"
                    }
                }
            }
        }
        close()
        return groups.groupBy { it.heading }
            .map { (_, gs) -> FslGroup(gs.first().heading, gs.flatMap { it.gateways }) }
            .filter { it.gateways.isNotEmpty() }
    }

    internal fun downloadHeadingShaped(text: String): Boolean =
        DOWNLOAD_HEADING.containsMatchIn(text)

    private val SERVER_LABEL_ACTION =
        Regex("""(?i)^(?:download|file|watch|play|get|stream|online)\b""")
    private val SERVER_LABEL_TRAILING = Regex("""(?i)\s*\bserver\b\s*$""")

    internal fun fslServerLabel(tag: String?, fallback: String): String {
        val label = tag?.trim().orEmpty()
        if (label.isBlank()) return fallback
        if (LinkNaming.languageLabel(label, includeCodes = false).isNotBlank()) return fallback
        if (SERVER_LABEL_ACTION.containsMatchIn(label)) return fallback
        if (GatewayKit.QUALITY_TEXT_RE.containsMatchIn(label)) return fallback
        return label.replace(SERVER_LABEL_TRAILING, "").trim().ifBlank { fallback }
    }

    internal data class GatewayLinks(val fastdl: List<String>, val cloud: List<String>)

    private val FASTDL_LINK =
        Regex("""https?://fastdl\.[a-z]{2,10}/embed(?:\.php)?\?download=[A-Za-z0-9_\-]+""", RegexOption.IGNORE_CASE)
    private val VCLOUD_LINK = Regex("""https?://vcloud\.[a-z]{2,10}/[A-Za-z0-9_\-]{6,}""")

    internal fun gatewayLinksOf(html: String): GatewayLinks {
        val normalized = html.replace("\\/", "/")
        val fastdl = FASTDL_LINK.findAll(normalized).map { it.value }.distinct().toList()
        val vcloud = VCLOUD_LINK.findAll(html).map { it.value }.distinct().toList()
        return GatewayLinks(fastdl, vcloud)
    }

    internal fun vcloudPageMatchesEpisode(pageTitle: String, type: String, season: Int, episode: Int): Boolean {
        if (type != "tv" || season <= 0 || episode <= 0) return true
        val tagged = VCLOUD_EPISODE_TAG.containsMatchIn(pageTitle)
        return !tagged || GatewayKit.episodeMatches(pageTitle, season, episode)
    }

    internal fun <T> episodeFirstOrder(all: List<T>, type: String, season: Int, episode: Int): List<T> {
        if (type != "tv" || season <= 0 || episode <= 0 || all.size <= 1) return all
        val start = (episode - 1).coerceIn(0, all.lastIndex)
        return all.drop(start) + all.take(start)
    }

    internal suspend fun vcloudR2Links(
        vcloudUrl: String,
        referer: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<Pair<String, String>> {
        val url = GatewayKit.healHost(vcloudUrl, "vcloud")
        val page = withTimeoutOrNull(15_000L) {
            catching { app.get(url, timeout = 15, headers = okHeaders(referer)).text }.getOrNull()
        } ?: return emptyList()
        val pageTitle = GatewayKit.HTML_TITLE.find(page)?.groupValues?.get(1)?.trim().orEmpty()
        if (GatewayKit.isArchiveUrl(pageTitle) || pageTitle.contains("complete season", ignoreCase = true)) return emptyList()
        if (!vcloudPageMatchesEpisode(pageTitle, type, season, episode)) return emptyList()
        val tokenUrl = VCLOUD_ATOB.find(page)?.groupValues?.get(1)
            ?.let { blob -> vcloudDoubleAtob(blob) }
            ?.takeIf { it.startsWith("http") } ?: return emptyList()
        val token = withTimeoutOrNull(15_000L) {
            catching { app.get(tokenUrl, timeout = 15, headers = okHeaders(url)).text }.getOrNull()
        } ?: return emptyList()
        val out = ArrayList<Pair<String, String>>()
        val seen = LinkedHashSet<String>()
        for (m in VCLOUD_BTN.findAll(token)) {
            val raw = m.groupValues[1].trim()
            val label = BRACKET_LABEL.find(m.groupValues[2].trim())?.groupValues?.get(1)?.trim()
                ?: m.groupValues[2].trim()
            val abs = if (raw.startsWith("http")) raw else {
                val origin = GatewayKit.ORIGIN.find(tokenUrl)?.value ?: continue
                "$origin${if (raw.startsWith('/')) raw else "/$raw"}"
            }
            if (GatewayKit.isArchiveUrl(abs)) continue
            if (R2_HOST.containsMatchIn(abs) && seen.add(abs)) {
                out += abs to label.take(20)
            }
        }
        for (gpdl in GPDL_URL.findAll(token).map { it.value }.distinct()) {
            for ((direct, quality, _) in GatewayKit.hubDriveFiles(gpdl, tokenUrl)) {
                if (seen.add(direct)) out += direct to quality
            }
        }
        return out
    }

    internal fun vcloudDoubleAtob(blob: String): String? {
        val inner = GatewayKit.b64Text(blob.trim()) ?: return null
        return GatewayKit.b64Text(inner.trim())
    }

    internal fun headingSizeOf(heading: String): String {
        HEADING_SIZE.find(heading)?.let { return GatewayKit.normalizeSizeToken(it.groupValues[1]).replace("/ZIP", "") }
        return GatewayKit.normalizeSizeToken(heading)
    }

    private val DOWNLOAD_HEADING = Regex(
        """(?i)(\d{3,4}p\b|4K|\d+(?:\.\d+)?\s?(?:GB|MB)|/ZiP|/ZIP|\bZIP\b|Batch|Season\s*\d|\bPack\b|DUAL\s*[- ]?AUDIO|HINDI|TAMIL|TELUGU|\bEP(?:\.|ISODE)?\s*\d|S\d{1,2}[\s._-]?E\d{1,3})""",
    )
    private val VCLOUD_BTN = Regex(
        """<a\b[^>]*href="([^"]+)"[^>]*>\s*(?:<[^>]+>\s*)*([^<]*(?:Download|Server|File)[^<]*)(?:<[^>]+>\s*)*</a>""",
        RegexOption.IGNORE_CASE,
    )
    private val VCLOUD_ATOB = Regex(
        """var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([A-Za-z0-9+/=]{16,})['"]\s*\)\s*\)""",
    )
    private val BRACKET_LABEL = Regex("""\[([^\]]+)]""")
    private val R2_HOST = Regex("""(r2\.cloudflarestorage\.com|r2\.dev)""", RegexOption.IGNORE_CASE)
    private val GPDL_URL =
        Regex("""https?://[^"' ]*gpdl[^"' ]*hubcloud[^"' ]+""", RegexOption.IGNORE_CASE)
    private val VCLOUD_EPISODE_TAG = Regex("""(?i)\bS\d{1,2}[\s._-]?E\d{1,3}\b""")
    private val HEADING_SIZE = Regex(
        """\[\s*(\d+(?:\.\d+)?\s*(?:GB|MB)(?:/E\b|/EP\b|/ZiP|/ZIP)?)\s*]""",
        RegexOption.IGNORE_CASE,
    )
}
