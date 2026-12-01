package com.indstream.resolvers.gateway

import com.indstream.CleanMissException
import com.indstream.Domains
import com.indstream.LinkNaming
import com.indstream.RawStream
import com.indstream.ServerSpec
import com.indstream.TitleMatch
import com.indstream.TmdbService
import com.indstream.kit.GatewayKit
import com.indstream.kit.catching
import com.indstream.kit.okHeaders
import com.indstream.kit.relUrl
import com.indstream.resolvers.ProviderResolver
import com.indstream.resolvers.ResolveContext
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

object FourKHDHubResolver : ProviderResolver {
    override val id = "4khdhub"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "hub file links"
    override val missMessage = "hub returned no streams (soft miss, no breaker trip)"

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
        var base = ""
        var searchHtml = ""
        var fallback: Pair<String, String>? = null
        val bases = (listOfNotNull(Domains.base("4khdhub")) +
            listOf("https://4khdhub.one", "https://4khdhub.com")).distinct()
        for (candidate in bases) {
            val html = withTimeoutOrNull(8_000L) {
                catching { app.get("$candidate/?s=${enc(title)}", timeout = 8, headers = okHeaders(candidate)).text }.getOrNull()
            }
            if (html.isNullOrBlank()) continue
            if (hubParseCards(html, candidate).isNotEmpty()) { base = candidate; searchHtml = html; break }
            if (fallback == null) fallback = candidate to html
        }
        if (base.isBlank()) {
            val f = fallback ?: throw CleanMissException("no search answer")
            base = f.first
            searchHtml = f.second
        }
        val cards = hubParseCards(searchHtml, base)
        if (cards.isEmpty()) throw CleanMissException("no search hits")
        val ranked = cards.map { it to TitleMatch.titleDistance(title, it.second) }
            .sortedByDescending { it.second }.take(3)
        if (ranked.isEmpty() || ranked[0].second < 0.6) throw CleanMissException("no match")
        for ((card, _) in ranked.take(2)) {
            val post = withTimeoutOrNull(8_000L) {
                catching { app.get(card.first, timeout = 8, headers = okHeaders(base)).text }.getOrNull()
            } ?: continue
            if (!GatewayKit.hubPostYearOk(post, year)) continue
            val items = GatewayKit.episodeOrSeason(
                hub4kItems(post), { it.title }, type, season, episode,
            ).sortedByDescending { GatewayKit.releaseHeightOf(it.title) }.take(8)
            val out = mutableListOf<RawStream>()
            for (item in items) {
                // Keep every language name from the source data for the audio label; hubLangOf
                // remains the priority bucket ("Multi" for Hindi+others) and is not shown.
                val langNames = LinkNaming.languageNames(item.languages)
                val lang = langNames.joinToString(", ")
                val audioLang = LinkNaming.languageLabel(item.languages).ifBlank { lang }
                val priority = when (hubLangOf(item.languages)) {
                    "Hindi" -> 4
                    "Multi" -> 2
                    else -> 1
                }
                for (gateway in item.gatewayUrls) {
                    val gwPage = withTimeoutOrNull(10_000L) {
                        catching { app.get(gateway, timeout = 10, headers = okHeaders(card.first)).text }.getOrNull()
                    } ?: continue
                    var resolvedDrive: String? = null
                    for (target in listOf(GatewayKit.rotatorTarget(gwPage), GatewayKit.jsRedirectTarget(gwPage))) {
                        if (target != null) { resolvedDrive = relUrl(gateway, target); break }
                    }
                    val driveUrl = resolvedDrive ?: continue
                    val finalDrive = if (driveUrl.contains("hubdrive.", ignoreCase = true)) {
                        val inner = withTimeoutOrNull(8_000L) {
                            catching { app.get(driveUrl, timeout = 8, headers = okHeaders(card.first)).text }.getOrNull()
                        }?.let { page ->
                            Jsoup.parse(page, driveUrl).select("a[href]").firstOrNull { a ->
                                a.attr("abs:href").contains("hubcloud", ignoreCase = true)
                            }?.attr("abs:href")
                        }
                        inner?.takeIf { it.startsWith("http") } ?: continue
                    } else driveUrl
                    val referer = GatewayKit.ORIGIN.find(finalDrive)?.value ?: "https://hubcloud.ist/"
                    val files = GatewayKit.hubDriveFiles(finalDrive, card.first)
                    for ((url, q, fileLang) in files) {
                        val qText = q.ifBlank { GatewayKit.HUB_QUALITY.find(item.title)?.value.orEmpty() }
                        val fileAudio = LinkNaming.languageLabel(fileLang)
                        val titleAudio = LinkNaming.languageLabel(item.title)
                        val audio = when {
                            fileAudio.isNotBlank() -> fileAudio
                            audioLang.isNotBlank() -> audioLang
                            titleAudio.isNotBlank() -> titleAudio
                            else -> lang
                        }
                        val audioPriority = when {
                            audio.contains(',') || audio == "Multi" -> 2
                            audio.startsWith("Hindi") -> 4
                            else -> 1
                        }
                        out += RawStream(
                            spec.id, "${spec.name} $qText".trim(), url,
                            url.contains(".m3u8", ignoreCase = true), referer,
                            GatewayKit.releaseHeightOf(qText.ifBlank { item.title }),
                            audioPriority = audioPriority, audioLabel = audio,
                            sizeLabel = item.size,
                            mediaLabel = item.title,
                        )
                    }
                    if (out.size >= GatewayKit.MAX_FILE_LINKS) break
                }
                if (out.size >= GatewayKit.MAX_FILE_LINKS) break
            }
            if (out.isNotEmpty()) return out
        }
        throw CleanMissException("no file links")
    }

    internal fun hubParseCards(html: String, base: String): List<Pair<String, String>> {
        val doc = Jsoup.parse(html, base)
        val out = LinkedHashMap<String, String>()
        doc.select("a.movie-card").forEach { a ->
            val href = a.attr("abs:href").trim()
            if (!href.startsWith("http")) return@forEach
            val title = a.attr("aria-label").removeSuffix(" details").trim()
                .ifBlank { a.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
                .ifBlank { a.text().trim() }
            if (title.isNotBlank()) out.putIfAbsent(href, title)
        }
        return out.map { it.key to it.value }
    }

    internal data class HubItem(
        val title: String,
        val size: String,
        val languages: String,
        val gatewayUrls: List<String>,
    )

    internal fun hub4kItems(html: String): List<HubItem> {
        val root = Jsoup.parse(html)
        return root.select("div.download-item, div.episode-download-item").mapNotNull { item ->
            val header = item.selectFirst("div.download-header")
            val title = (header?.selectFirst("div.flex-1, .font-semibold")
                ?: item.selectFirst(".episode-file-title, .file-title"))
                ?.text()?.trim().orEmpty().ifBlank { header?.text()?.trim().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            val badges = (header?.select("code .badge, .badge")
                ?: item.select(".badge-size, .badge-psa, .badge")).map { it.text().trim() }
            val size = badges.firstOrNull { GatewayKit.normalizeSizeToken(it).isNotBlank() }
                ?.let { GatewayKit.normalizeSizeToken(it) }.orEmpty()
            val langs = (badges + item.select(".badge").map { it.text().trim() })
                .filter { HUB_LANG_RE.containsMatchIn(it) }
                .distinct()
                .joinToString(" ")
            val gateways = item.select("a[href]").mapNotNull { a ->
                val href = a.attr("href").trim()
                if (!href.startsWith("http")) return@mapNotNull null
                if (!HUB_GATEWAY_HOST.containsMatchIn(href)) {
                    return@mapNotNull null
                }
                href to a.text().contains("hubcloud", ignoreCase = true)
            }.sortedByDescending { if (it.second) 1 else 0 }
                .map { it.first }.distinct()
            HubItem(title, size, langs, gateways)
        }.filter { it.gatewayUrls.isNotEmpty() }
    }

    internal fun hubLangOf(languages: String): String {
        val s = languages.lowercase()
        return when {
            // Hindi mixed with any other listed language is the ambiguity bucket (priority only).
            s.contains("hindi") && HUB_OTHER_LANG.containsMatchIn(s) -> "Multi"
            s.contains("hindi") -> "Hindi"
            else -> LinkNaming.languageLabel(languages).ifBlank { "" }
        }
    }

    private val HUB_OTHER_LANG =
        Regex("""english|dual|multi|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|urdu|japanese|korean|chinese""")
    private val HUB_LANG_RE =
        Regex("""(?i)\b(hindi|english|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|dual|multi)\b""")
    private val HUB_GATEWAY_HOST = Regex("""greenmotors|hubcloud|hubdrive""", RegexOption.IGNORE_CASE)
}
