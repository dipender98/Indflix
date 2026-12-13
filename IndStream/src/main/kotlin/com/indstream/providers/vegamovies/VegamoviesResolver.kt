package com.indstream.providers.vegamovies

import com.indstream.Config
import com.indstream.Domains
import com.indstream.catalog.TitleMatch
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.indstream.shared.CleanMissException
import com.indstream.shared.RawStream
import com.indstream.util.GatewayKit
import com.indstream.util.LinkNaming
import com.indstream.util.catching
import com.indstream.util.okHeaders
import com.indstream.util.relUrl
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object VegamoviesResolver : ProviderResolver {
    override val id = "vegamovies"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "download file links"
    override val missMessage = "download provider returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val (title, year) = GatewayKit.titleYear(ctx.tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val out = mutableListOf<RawStream>()
        val seen = HashSet<String>()
        for ((family, seed, bootstrap) in seeds()) {
            val base = vegamoviesBase(family, seed, bootstrap) ?: continue
            val json = getText("$base/ts-search.php?q=${enc(title)}&page=1", 8)?.first ?: continue
            val hits = searchHits(json)
            if (hits.isEmpty()) continue
            val ranked = hits.map { it to TitleMatch.titleDistance(title, it.second) }
                .sortedByDescending { it.second }
                .filter { (hit, _) ->
                    year == null || TitleMatch.yearMatches(year.toIntOrNull(), TitleMatch.parseYear(hit.second))
                }
                .take(2)
            for ((hitPair, _) in ranked) {
                val permalink = relUrl(base, hitPair.first)
                val post = getText(permalink, 10)?.first ?: continue
                val groups = GatewayKit.episodeOrSeason(
                    groups(post), { it.heading }, type, season, episode,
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
                    fun emit(url: String, sourceLabel: String?) {
                        if (!seen.add(url)) return
                        val hint = GatewayKit.releaseHeightOf(qText.ifBlank { group.heading })
                        if (hint in 1 until Config.MIN_HEIGHT) return
                        val serverName = listOf(serverLabel(sourceLabel, spec.name), qText)
                            .filter { it.isNotBlank() }.joinToString(" ")
                        out += RawStream(
                            spec.id, serverName, url,
                            url.contains(".m3u8", ignoreCase = true),
                            GatewayKit.ORIGIN.find(url)?.value,
                            hint,
                            audioPriority = priority, audioLabel = lang,
                            sizeLabel = size,
                            mediaLabel = group.heading,
                        )
                        perGroup++
                    }
                    for (gateway in group.gateways) {
                        if (perGroup >= 3) break
                        if (gateway.contains("vcloud.", ignoreCase = true)) {
                            for ((url, label) in vcloudR2Links(gateway, gateway, type, season, episode)) {
                                emit(url, label)
                                if (perGroup >= 3) break
                            }
                            continue
                        }
                        val expanded = getText(gateway, 15)?.first ?: continue
                        val links = gatewayLinksOf(expanded)
                        for (vcloud in episodeFirstOrder(links.cloud, type, season, episode)) {
                            for ((url, label) in vcloudR2Links(vcloud, gateway, type, season, episode)) {
                                emit(url, label)
                                if (perGroup >= 3) break
                            }
                            if (perGroup >= 3) break
                        }
                        for (embed in episodeFirstOrder(links.fastdl, type, season, episode)) {
                            if (perGroup >= 3) break
                            val direct = resolveFastdl(embed, gateway) ?: continue
                            emit(direct, "")
                        }
                        if (perGroup < 3 && gateway.contains("gdflix", ignoreCase = true)) {
                            for ((url, quality, _) in GatewayKit.gdflixFiles(gateway, permalink)) {
                                emit(url, quality)
                                if (perGroup >= 3) break
                            }
                        }
                    }
                    if (out.size >= GatewayKit.MAX_FILE_LINKS) break
                }
                if (out.isNotEmpty()) break
            }
            if (out.isNotEmpty()) break
        }
        if (out.isEmpty()) throw CleanMissException("no file links")
        return out
    }

    private val SEEDS = listOf(
        Triple("vegamovies", "https://vegamovies.latino", "https://new1.vegamovies.lease"),
        Triple("rogmovies", "https://rogmovies.beauty", "https://rogmovies.one"),
    )

    internal suspend fun seeds(): List<Triple<String, String, String?>> {
        val remote = listOf("vegamovies", "rogmovies").mapNotNull { key ->
            Domains.base(key)?.let { Triple(key, it, null) }
        }
        return (remote + SEEDS).distinctBy { it.first }
    }

    private const val LANDING_PROBE = "/?re=vg&t=2"
    private const val INDEX_PROBE = "film"
    private val baseCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    internal fun isLanding(html: String): Boolean =
        html.contains("qikly.pro/host") || html.contains("id=\"stx\"")

    internal fun domainCandidates(html: String, family: String): List<String> =
        Regex("""https?://[a-z0-9.\-]*$family\.[a-z]{2,10}""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.value.lowercase() }
            .filterNot { it.contains("apk") || it.endsWith(".cfd") }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }
            .map { it.key }

    private suspend fun getText(url: String, timeoutSec: Long = 12): Pair<String, String>? {
        val res = withTimeoutOrNull(timeoutSec * 1000L) {
            catching { app.get(url, timeout = timeoutSec, headers = okHeaders(url)) }.getOrNull()
        } ?: return null
        return res.text to res.url
    }

    private suspend fun live(seed: String, bootstrap: String?): Pair<String, String>? {
        val (html0, url0) = getText(seed, 10)
            ?: (bootstrap?.let { getText(it, 10) } ?: return null)
        if (!isLanding(html0)) return html0 to url0
        val origin = GatewayKit.ORIGIN.find(url0)?.value ?: return null
        val probed = getText(origin + LANDING_PROBE, 12) ?: return null
        return if (isLanding(probed.first)) null else probed
    }

    internal suspend fun vegamoviesBase(family: String, seed: String, bootstrap: String?): String? {
        baseCache[family]?.let { (cached, at) ->
            if (System.currentTimeMillis() - at < 30 * 60_000L) return cached
        }
        val (html, url) = live(seed, bootstrap) ?: return null
        val origin = GatewayKit.ORIGIN.find(url)?.value ?: url
        val candidates = (listOf(origin) + domainCandidates(html, family)).distinct()
        for (candidate in candidates) {
            val body = getText("$candidate/ts-search.php?q=$INDEX_PROBE", 8)?.first
            if (body != null && body.trimStart().startsWith("{")) {
                baseCache[family] = candidate to System.currentTimeMillis()
                return candidate
            }
        }
        return candidates.firstOrNull()
    }

    internal fun searchHits(json: String): List<Pair<String, String>> {
        val root = catching { org.json.JSONObject(json) }.getOrNull() ?: return emptyList()
        val hits = root.optJSONArray("hits") ?: return emptyList()
        return (0 until hits.length()).mapNotNull { i ->
            val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: return@mapNotNull null
            val permalink = doc.optString("permalink").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            permalink to doc.optString("post_title")
        }.filter { it.second.isNotBlank() }
    }

    internal data class Group(val heading: String, val gateways: List<String>)

    private val GATEWAY_LINK = Regex(
        """https?://[a-z0-9.\-]*(?:nexdrive|gdflix|filepress|vcloud)\.[a-z]{2,10}/[^\s"'<>\\]+""",
        RegexOption.IGNORE_CASE,
    )

    internal fun groups(html: String): List<Group> {
        val doc = Jsoup.parse(html)
        val entry = doc.selectFirst("div.entry-content, article, main") ?: doc.body()
        val groups = ArrayList<Group>()
        var heading = ""
        var anchors = ArrayList<String>()
        fun close() {
            if (anchors.isNotEmpty() && heading.isNotBlank()) groups += Group(heading, anchors.distinct())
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
                    if (GATEWAY_LINK.containsMatchIn(href)) {
                        anchors += if (href.contains("vcloud.", ignoreCase = true)) href else href.trimEnd('/') + "/"
                    }
                }
            }
        }
        close()
        return groups.groupBy { it.heading }
            .map { (_, gs) -> Group(gs.first().heading, gs.flatMap { it.gateways }) }
            .filter { it.gateways.isNotEmpty() }
    }

    internal fun downloadHeadingShaped(text: String): Boolean =
        DOWNLOAD_HEADING.containsMatchIn(text)

    private val SERVER_LABEL_ACTION =
        Regex("""(?i)^(?:download|file|watch|play|get|stream|online)\b""")
    private val SERVER_LABEL_TRAILING = Regex("""(?i)\s*\bserver\b\s*$""")

    internal fun serverLabel(tag: String?, fallback: String): String {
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
        val normalized = html.replace("\\\\/", "/").replace("\\/", "/").replace("&amp;", "&")
        val fastdl = FASTDL_LINK.findAll(normalized).map { it.value }.distinct().toList()
        val cloud = VCLOUD_LINK.findAll(normalized).map { it.value }.distinct().toList()
        return GatewayLinks(fastdl, cloud)
    }

    internal fun fastdlDirect(body: String): String? {
        val normalized = body.replace("&amp;", "&")
        REURL_LINK.find(normalized)?.groupValues?.get(1)?.let { cand ->
            GatewayKit.GOOGLE_VIDEO.find(cand)?.value?.let { return it }
        }
        REURL_PARAM.findAll(normalized).forEach { m ->
            val raw = m.groupValues[1]
            GatewayKit.GOOGLE_VIDEO.find(raw)?.value?.let { return it }
            catching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull()
                ?.let { GatewayKit.GOOGLE_VIDEO.find(it)?.value }?.let { return it }
        }
        return GatewayKit.GOOGLE_VIDEO.find(normalized)?.value
    }

    internal suspend fun resolveFastdl(embedUrl: String, referer: String): String? {
        val res = withTimeoutOrNull(12_000L) {
            catching { app.get(embedUrl, timeout = 12, headers = okHeaders(referer)) }.getOrNull()
        } ?: return null
        val body = catching { res.text }.getOrNull().orEmpty()
        return fastdlDirect(body) ?: GatewayKit.googleVideoLink(body, res.url)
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

    private val REURL_LINK = Regex(
        """https?://fastdl\.[a-z]{2,10}/dl\.php\?link=(https?://[^\s"'<>)\\]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val REURL_PARAM = Regex("""dl\.php\?link=([^"'<>\s\\]+)""", RegexOption.IGNORE_CASE)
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
