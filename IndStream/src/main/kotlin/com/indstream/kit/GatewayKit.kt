package com.indstream.kit

import android.util.Log
import com.indstream.resolvers.GdMirrorResolver
import com.indstream.resolvers.ResolveContext
import com.indstream.resolvers.VidBoltResolver
import com.indstream.resolvers.VidriftResolver
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup

import com.indstream.Base64Kit
import com.indstream.CleanMissException
import com.indstream.Domains
import com.indstream.HttpKit
import com.indstream.LinkNaming
import com.indstream.RawStream
import com.indstream.ServerFarm
import com.indstream.ServerIdType
import com.indstream.ServerSpec
import com.indstream.StreamEngine
import com.indstream.TitleMatch
import com.indstream.TmdbService
// Gateway/file-host family shared helpers and provider resolvers.

internal object GatewayKit {

    internal fun releaseLanguageOf(text: String?): String {
        val raw = text.orEmpty()
        // Release titles are free-form: treat short ISO codes as noise there, so a title
        // such as "It 2017" is not reported as Italian.
        val names = LinkNaming.languageNames(raw, includeCodes = false).toSet()
        return when {
            "Hindi" in names -> "Hindi"
            "Tamil" in names -> "Tamil"
            "Telugu" in names -> "Telugu"
            MULTI_WORD.containsMatchIn(raw.uppercase()) -> "Multi"
            "English" in names -> "English"
            else -> ""
        }
    }

    internal fun releaseHeightOf(text: String?): Int {
        val u = (text ?: "").uppercase()
        return when {
            u.contains("2160P") || FOUR_K_WORD.containsMatchIn(u) -> 2160
            u.contains("1080P") -> 1080
            u.contains("720P") -> 720
            u.contains("480P") -> 480
            else -> 0
        }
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
        url.contains("iqsmartgames", ignoreCase = true) ||
            url.contains("streams.iqsmartgames.com", ignoreCase = true) -> "gdmirror"
        else -> null
    }

    internal fun vidoutUrls(body: String): List<String> {
        val text = body.trim()
        if (text.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        fun add(value: String?) {
            val u = value?.trim().orEmpty()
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
                qualityHint = StreamEngine.heightHintOf(url),
                extraHeaders = mapOf("Referer" to "https://vidout.pages.dev/"),
            )
        }
    }

    internal fun titleHits(html: String, base: String): List<Pair<String, String>> {
        val doc = Jsoup.parse(html, base)
        val out = LinkedHashMap<String, String>()
        doc.select(
            "h2.entry-title a[href], h2.post-title a[href], h3.entry-title a[href], " +
                "h3.simple-grid-grid-post-title a[href], .entry-title a[href], .post-title a[href]",
        ).forEach { a ->
            val href = a.attr("abs:href").trim()
            if (!href.startsWith("http")) return@forEach
            if (NON_CONTENT_PATH.containsMatchIn(href)) return@forEach
            val title = a.text().trim().ifBlank { a.attr("title").trim() }
            if (title.isNotBlank()) out.putIfAbsent(href, title)
        }
        doc.select("a[href] > p").forEach { p ->
            val a = p.parent() ?: return@forEach
            val href = a.attr("abs:href").trim()
            if (!href.startsWith("http")) return@forEach
            if (NON_CONTENT_PATH.containsMatchIn(href)) return@forEach
            val title = a.text().trim()
            if (title.isNotBlank()) out.putIfAbsent(href, title)
        }
        return out.map { it.key to it.value }
    }

    internal fun ariaHits(html: String, base: String): List<Pair<String, String>> =
        Jsoup.parse(html, base).select("a[href][aria-label]").mapNotNull { a ->
            val href = a.attr("abs:href").trim()
            val title = a.attr("aria-label").trim()
            if (!href.startsWith("http") || title.isBlank()) return@mapNotNull null
            if (NON_CONTENT_PATH_BASIC.containsMatchIn(href)) return@mapNotNull null
            href to title
        }.distinctBy { it.first }

    internal fun posterHits(html: String, base: String): List<Pair<String, String>> =
        Jsoup.parse(html, base).select("a[href][data-wpel-link]").mapNotNull { a ->
            val href = a.attr("abs:href").trim()
            if (!href.startsWith("http")) return@mapNotNull null
            if (NON_CONTENT_PATH_BASIC.containsMatchIn(href)) return@mapNotNull null
            val title = a.selectFirst(".poster-title")?.text()?.trim().orEmpty()
                .ifBlank { a.attr("title").trim() }
                .ifBlank { a.text().trim().take(120) }
            if (title.isBlank()) return@mapNotNull null
            href to title
        }.distinctBy { it.first }

    internal fun headingAnchorHits(html: String, base: String, hrefMatch: Regex): List<Pair<String, String>> {
        val doc = Jsoup.parse(html, base)
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href").trim()
            if (!href.startsWith("http") || !hrefMatch.containsMatchIn(href)) return@mapNotNull null
            val label = a.text().trim()
            var node: org.jsoup.nodes.Element? = a
            var heading = ""
            while (node != null && heading.isBlank()) {
                val prev = node.previousElementSibling()
                if (prev != null && HEADING_TAG.matches(prev.tagName())) heading = prev.text().trim()
                node = node.parent()
            }
            val low = label.lowercase()
            val generic = label.length < 8 || low == "download link" || low == "download links" ||
                low == "download now" || low == "get links"
            val merged = when {
                heading.isBlank() || label.contains(heading, true) -> label
                heading.contains(label, true) || generic -> heading
                else -> "$heading $label"
            }
            href to merged
        }.distinctBy { it.first }
    }

    internal fun fileHostLinks(html: String, base: String): List<Pair<String, String>> {
        return Jsoup.parse(html, base).select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href").trim()
            if (!href.startsWith("http") || !FILE_HOST_RE.containsMatchIn(href)) return@mapNotNull null
            if (isArchiveUrl(href) || href.contains(".php?", true) || href.contains("/admin", true) ||
                href.contains("pixel.", true) || href.contains("/tg/", true) || href.contains("t.me", true)
            ) return@mapNotNull null
            href to a.text().trim()
        }.distinctBy { it.first }
    }

    internal fun qualityText(text: String): String {
        val value = QUALITY_TEXT_RE.find(text)?.value ?: return ""
        return if (value.equals("4k", true)) "4K" else value.lowercase()
    }

    internal fun fileNameMatches(title: String, year: String?, file: String): Boolean {
        val normalized = TitleMatch.normalizeTitle(file)
        val tokens = TitleMatch.normalizeTitle(title).split(" ").filter { it.length > 2 }
        if (tokens.isEmpty() || !tokens.all { normalized.contains(it) }) return false
        val expected = year?.toIntOrNull() ?: return true
        val actual = TitleMatch.parseYear(file) ?: return true
        return TitleMatch.yearMatches(expected, actual, tolerance = 1)
    }

    /**
     * Movies must land on the right year. TV posts are labelled with the air year of the
     * latest season, which can be several years after the show started, so only reject a post
     * that is older than the show.
     */
    internal fun postYearMatches(expectedYear: Int?, candidateYear: Int?, type: String): Boolean {
        if (expectedYear == null || candidateYear == null) return true
        if (type == "movie") return TitleMatch.yearMatches(expectedYear, candidateYear, tolerance = 0)
        return candidateYear >= expectedYear - 1
    }

    internal fun rankedHits(
        hits: List<Pair<String, String>>,
        title: String,
        year: String?,
        limit: Int = 2,
    ): List<String> {
        val y = year?.toIntOrNull()
        return hits.map { it to TitleMatch.titleDistance(title, it.second) }
            .filter { (hit, _) -> TitleMatch.isRelevant(title, hit.second, y, TitleMatch.parseYear(hit.second)) }
            .sortedByDescending { it.second }
            .map { it.first.first }
            .take(limit)
    }

    /** Download listings pack quality and size into titles, so distance alone misranks them: exact year wins first. */
    internal fun rankedPosts(hits: List<Pair<String, String>>, title: String, year: String?): List<String> {
        val y = year?.toIntOrNull()
        return rankedHits(hits, title, year, limit = 6)
            .sortedByDescending { url ->
                val label = hits.firstOrNull { it.first == url }?.second.orEmpty()
                if (y != null && TitleMatch.parseYear(label) == y) 1 else 0
            }
            .take(4)
    }

    internal fun hubPostYearOk(html: String, year: String?): Boolean {
        if (year.isNullOrBlank()) return true
        val title = OG_TITLE.find(html)?.groupValues?.get(1)
            ?: HTML_TITLE.find(html)?.groupValues?.get(1)
            ?: return true
        return title.contains(year)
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
            val size = badges.firstOrNull { normalizeSizeToken(it).isNotBlank() }
                ?.let { normalizeSizeToken(it) }.orEmpty()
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

    internal fun normalizeSizeToken(text: String): String =
        SIZE_TOKEN.find(text)?.value?.replace(" ", "")?.uppercase().orEmpty()

    internal fun rot13(text: String): String = buildString {
        for (c in text) when {
            c in 'A'..'Z' -> append('A' + (c - 'A' + 13) % 26)
            c in 'a'..'z' -> append('a' + (c - 'a' + 13) % 26)
            else -> append(c)
        }
    }

    internal fun b64Text(input: String): String? {
        val clean = input.filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
        if (clean.length < 4 || clean.length % 4 == 1) return null
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return catching { String(Base64Kit.decode(padded), Charsets.UTF_8) }.getOrNull()
    }

    internal val ROTATOR_BLOB = Regex("""'o'\s*,\s*'([A-Za-z0-9+/=]{16,})[^']*'""")
    internal val ROTATOR_WP_BLOB = Regex("""ck\('_wp_http_\d+','([^']+)'""")
    internal val ROTATOR_O_TOKEN = Regex("\"o\"\\s*:\\s*\"([A-Za-z0-9+/=]{10,})")
    internal val JS_LOCATION = Regex(
        """(?:window\.)?location(?:\.href)?\s*=\s*['"](https?://[^'"]+)['"]""",
        RegexOption.IGNORE_CASE,
    )
    internal val META_REFRESH = Regex(
        """<meta\s+http-equiv=["']refresh["'][^>]*content=["'][^;]*;\s*url=([^"']+)""",
        RegexOption.IGNORE_CASE,
    )
    internal val STORED_REDIRECT = Regex("""s\('o','([A-Za-z0-9+/=]+)'""")
    internal val DIRECT_URL = Regex("""https?://[^\s"'<>\\]+""")

    internal fun rotatorTarget(pageHtml: String): String? {
        val blob = ROTATOR_BLOB.find(pageHtml)?.groupValues?.get(1)
            ?: ROTATOR_WP_BLOB.find(pageHtml)?.groupValues?.get(1)
            ?: return null
        val l1 = b64Text(blob) ?: return null
        val l2 = b64Text(l1) ?: return null
        val jsonText = b64Text(rot13(l2)) ?: return null
        val oToken = ROTATOR_O_TOKEN.find(jsonText)?.groupValues?.get(1)
        val wrapped = catching { org.json.JSONObject(jsonText) }.getOrNull()
            ?: oToken?.takeIf { b64Text(it)?.startsWith("http") == true }
                ?.let { org.json.JSONObject("{\"o\":\"$it\"}") }
            ?: return null
        val url = b64Text(wrapped.optString("o"))?.trim() ?: return null
        return url.takeIf { it.startsWith("http") }
    }

    /** Best-effort extraction of a JS/meta redirect target from gateway pages. */
    internal fun jsRedirectTarget(pageHtml: String): String? {
        JS_LOCATION.find(pageHtml)?.groupValues?.get(1)?.let { return it }
        META_REFRESH.find(pageHtml)?.groupValues?.get(1)?.let { return it.trim() }
        val stored = STORED_REDIRECT.find(pageHtml)?.groupValues?.get(1) ?: return null
        var payload: String? = stored
        repeat(6) {
            val decoded = payload?.let { b64Text(it) } ?: return null
            DIRECT_URL.find(decoded)?.value?.let { return it }
            payload = decoded
        }
        return null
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

    internal fun isArchiveUrl(url: String): Boolean = ARCHIVE_URL.containsMatchIn(url)

    internal fun hubFileButtons(html: String): List<Triple<String, String, String>> {
        val doc = Jsoup.parse(html)
        val headText = doc.selectFirst(".card-header")?.text().orEmpty()
        val headQ = releaseHeightOf(headText)
        val headLang = LinkNaming.languageLabel(headText)
        val out = mutableListOf<Triple<String, String, String>>()
        for (a in doc.select("a[href]")) {
            if (!BTN_CLASS.containsMatchIn(a.className())) continue
            var url = a.attr("href").trim()
            if (!url.startsWith("http")) continue
            if (isArchiveUrl(url)) continue
            if (url.contains("facebook.") || url.contains("twitter.") || url.contains("t.me") ||
                url.contains("/tg/") || url.contains("/admin")
            ) continue
            url = PIXELDRAIN_SHORT.find(url)?.let {
                url.replace("/u/${it.groupValues[1]}", "/api/file/${it.groupValues[1]}")
            } ?: url
            val text = a.text().trim()
            val q = releaseHeightOf(text).takeIf { it > 0 } ?: headQ
            out += Triple(url, if (q > 0) "${q}p" else "", LinkNaming.languageLabel(text).ifBlank { headLang })
        }
        return out.distinctBy { it.first }
    }

    internal fun pixelDirectFromFinalUrl(finalUrl: String?): String? {
        if (finalUrl.isNullOrBlank()) return null
        val m = Regex("""[?&]link=([^\s"]+)""").find(finalUrl)
        if (m != null) {
            val raw = m.groupValues[1].trim()
            val direct = if (raw.contains('%')) {
                catching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull()
            } else raw
            return direct?.trim()?.takeIf { it.startsWith("http") }
        }
        if (finalUrl.contains("pixel.", true) || finalUrl.contains("workers.dev", true) ||
            finalUrl.contains("dl.php", true)
        ) return null
        return finalUrl.trim().takeIf { it.startsWith("http") }
    }

    internal suspend fun pixelChainDirect(url: String): String? {
        val finalUrl = withTimeoutOrNull(10_000L) {
            catching { app.get(url, timeout = 10, headers = okHeaders(url)).url }.getOrNull()
        } ?: return null
        return pixelDirectFromFinalUrl(finalUrl)
    }

    internal val REURL_VAR = Regex("""var\s+reurl\s*=\s*"([^"]+)"""")
    internal val HUB_DRIVE_NEXT = Regex("""https?://hubcloud\.[a-z.]+/drive/[A-Za-z0-9]+""")

    internal suspend fun hubDriveFiles(driveUrl: String, referer: String): List<Triple<String, String, String>> {
        if (driveUrl.contains("hubdrive.", ignoreCase = true) || driveUrl.contains("hubcdn.", ignoreCase = true)) {
            val index = fetchText(driveUrl, referer) ?: return emptyList()
            val reurl = REURL_VAR.find(index)?.groupValues?.get(1)
            val direct = reurl?.substringAfter("r=", "")
                ?.replace('-', '+')?.replace('_', '/')
                ?.let { b64Text(it) }
                ?.substringAfter("link=", "")
                ?.takeIf { it.startsWith("http") }
            if (direct != null) return listOf(Triple(direct, qualityText(direct), ""))
            val next = HUB_DRIVE_NEXT.find(index)?.value ?: return emptyList()
            return hubDriveFiles(next, driveUrl)
        }
        val healed = when {
            driveUrl.contains("vcloud.", ignoreCase = true) -> healHost(driveUrl, "vcloud")
            driveUrl.contains("hubcloud.", ignoreCase = true) -> healHost(driveUrl, "hubcloud")
            else -> driveUrl
        }
        var url = driveUrl
        var drive = ""
        var finalUrl = driveUrl
        for (candidate in listOf(driveUrl, healed).distinct()) {
            val res = withTimeoutOrNull(8_000L) {
                catching { app.get(candidate, timeout = 8, headers = okHeaders(referer)) }.getOrNull()
            } ?: continue
            if (res.text.isBlank()) continue
            url = candidate
            drive = res.text
            finalUrl = res.url
            break
        }
        if (drive.isBlank()) return emptyList()
        googleVideoLink(drive, finalUrl)?.let { return listOf(Triple(it, qualityText(drive), "")) }
        val tokenUrl = TOKEN_URL_ABS.find(drive)?.value
            ?: TOKEN_URL_REL.find(drive)?.value?.let { tokenHref ->
                val origin = ORIGIN.find(url)?.value ?: return emptyList()
                "$origin/$tokenHref"
            } ?: return emptyList()
        val page = withTimeoutOrNull(10_000L) {
            catching { app.get(tokenUrl, timeout = 10, headers = okHeaders(url)).text }.getOrNull()
        } ?: return emptyList()
        return hubFileButtons(page).take(MAX_FILE_LINKS).mapNotNull { (u, q, lang) ->
            if (u.contains("pixel.", true) || u.contains("workers.dev", true) ||
                u.contains("dl.php?link=", true)
            ) {
                pixelChainDirect(u)?.let { direct ->
                    Triple(direct, q.ifBlank { qualityText(direct) }, lang)
                }
            } else Triple(u, q, lang)
        }
    }

    internal fun googleVideoLink(html: String, finalUrl: String): String? {
        val raw = GOOGLE_VIDEO.find(html)?.groupValues?.get(1)
            ?: finalUrl.substringAfter("dl.php?link=", "")
                .takeIf { it.startsWith("http") }
            ?: return null
        return java.net.URLDecoder.decode(raw.replace("&amp;", "&"), "UTF-8")
            .takeIf { it.startsWith("http") }
    }


    internal fun pixeldrainDirect(url: String): String? {
        val m = PIXELDRAIN_PAGE.find(url) ?: return null
        return "${m.groupValues[1]}/api/file/${m.groupValues[2]}"
    }

    internal fun rawFile(
        spec: ServerSpec,
        label: String,
        url: String,
        referer: String,
        language: String,
        size: String,
    ): RawStream {
        val quality = qualityText(label)
        val lang = language.ifBlank { releaseLanguageOf(label) }
        return RawStream(
            spec.id,
            listOf(spec.name, quality).filter { it.isNotBlank() }.joinToString(" "),
            url,
            url.contains(".m3u8", ignoreCase = true),
            referer,
            releaseHeightOf(label),
            audioPriority = when {
                lang.contains(',') || lang == "Multi" -> 2
                lang.startsWith("Hindi") -> 4
                else -> 1
            },
            audioLabel = lang,
            sizeLabel = size,
            mediaLabel = label,
        )
    }

    internal suspend fun gdshineStream(host: String, referer: String): Pair<String, String>? {
        val shortId = GDSHINE_SHORT.find(host)?.groupValues?.get(1) ?: return null
        val origin = ORIGIN.find(host)?.value ?: return null
        val info = fetchText("$origin/api/files/s/$shortId", referer) ?: return null
        val id = catching { org.json.JSONObject(info) }.getOrNull()
            ?.optJSONObject("data")?.optString("id").orEmpty()
        if (id.isBlank()) return null
        val mirror = fetchText("$origin/api/gp/mirror/$id", referer) ?: return null
        val data = catching { org.json.JSONObject(mirror) }.getOrNull()
            ?.optJSONObject("data") ?: return null
        val stream = data.optString("url")
        if (!stream.startsWith("http")) return null
        val name = data.optString("filename")
        return stream to qualityText(name)
    }

    internal suspend fun hostStreams(
        spec: ServerSpec,
        hosts: List<Pair<String, String>>,
        label: String,
        referer: String,
        language: String,
        size: String,
    ): List<RawStream> {
        val out = mutableListOf<RawStream>()
        for ((host, hostLabel) in hosts) {
            val richLangs = (LinkNaming.languageNames(hostLabel) + LinkNaming.languageNames(label))
                .distinct()
            val hostLang = if (richLangs.isNotEmpty()) richLangs.joinToString(", ")
                else releaseLanguageOf(hostLabel).ifBlank { language }
            val pixeldrain = pixeldrainDirect(host)
            if (pixeldrain != null) {
                out += rawFile(spec, label.ifBlank { hostLabel }, pixeldrain, referer, hostLang, size)
                continue
            }
            if (host.contains("gdshine.", ignoreCase = true)) {
                val stream = gdshineStream(host, referer) ?: continue
                out += rawFile(
                    spec, label.ifBlank { stream.second }, stream.first, referer, hostLang, size,
                )
                continue
            }
            if (VIDEO_EXT.containsMatchIn(host) || DIRECT_FILE_HOST_RE.containsMatchIn(host)) {
                out += rawFile(spec, label.ifBlank { hostLabel }, host, referer, hostLang, size)
                continue
            }
            if (host.contains("hubcloud.", ignoreCase = true) ||
                host.contains("hubdrive.", ignoreCase = true) ||
                host.contains("hubcdn.", ignoreCase = true)
            ) {
                for ((url, quality, fileLang) in hubDriveFiles(host, referer)) {
                    out += rawFile(
                        spec, label.ifBlank { quality }, url, referer,
                        fileLang.ifBlank { hostLang }, size,
                    )
                }
            }
        }
        return out
    }

    internal fun episodeMatches(text: String, season: Int, episode: Int): Boolean {
        val ep = "0?$episode"
        if (Regex("""(?i)\bS0?$season[\s._-]*(?:E|EP|EPISODE)[\s._-]*$ep\b""")
                .containsMatchIn(text)
        ) return true
        if (Regex("""(?i)\b$season\s*x\s*$ep\b""").containsMatchIn(text)) return true
        val taggedSeason = TAGGED_SEASON.containsMatchIn(text)
        return !taggedSeason && Regex("""(?i)\b(?:EP?|EPISODE)[\s._-]*$ep\b""")
            .containsMatchIn(text)
    }

    internal fun seasonPackMatches(text: String, season: Int): Boolean =
        Regex("""(?i)\bS0?$season(?!\s*[._-]?E\d)""").containsMatchIn(text) ||
            Regex("""(?i)\bSeason\s*0?$season\b""").containsMatchIn(text)

    internal fun <T> episodeOrSeason(
        all: List<T>,
        text: (T) -> String,
        type: String,
        season: Int,
        episode: Int,
    ): List<T> {
        if (type == "movie" || season <= 0) return all
        val exact = all.filter { episodeMatches(text(it), season, episode) }
        return exact.ifEmpty { all.filter { seasonPackMatches(text(it), season) } }
    }

    internal suspend fun healHost(url: String, key: String): String {
        val live = Domains.base(key) ?: return url
        val old = ORIGIN.find(url)?.value ?: return url
        val oldHost = old.substringAfter("://").substringBefore('/')
        val liveHost = live.substringAfter("://").substringBefore('/')
        if (oldHost.equals(liveHost, ignoreCase = true)) return url
        if (oldHost.count { it == '.' } > liveHost.count { it == '.' }) return url
        return live + url.removePrefix(old)
    }

    internal suspend fun resolveHub4k(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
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
            if (!hubPostYearOk(post, year)) continue
            val items = episodeOrSeason(
                hub4kItems(post), { it.title }, type, season, episode,
            ).sortedByDescending { releaseHeightOf(it.title) }.take(8)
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
                    for (target in listOf(rotatorTarget(gwPage), jsRedirectTarget(gwPage))) {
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
                    val referer = ORIGIN.find(finalDrive)?.value ?: "https://hubcloud.ist/"
                    val files = hubDriveFiles(finalDrive, card.first)
                    for ((url, q, fileLang) in files) {
                        val qText = q.ifBlank { HUB_QUALITY.find(item.title)?.value.orEmpty() }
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
                            releaseHeightOf(qText.ifBlank { item.title }),
                            audioPriority = audioPriority, audioLabel = audio,
                            sizeLabel = item.size,
                            mediaLabel = item.title,
                        )
                    }
                    if (out.size >= MAX_FILE_LINKS) break
                }
                if (out.size >= MAX_FILE_LINKS) break
            }
            if (out.isNotEmpty()) return out
        }
        throw CleanMissException("no file links")
    }


    internal const val TITLE_CACHE_TTL_MS = 60 * 60 * 1000L
    internal val titleMetaCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Pair<String, String?>, Long>>()

    internal suspend fun titleYear(tmdbId: Int, type: String): Pair<String, String?> {
        val key = "$tmdbId|$type"
        titleMetaCache[key]?.takeIf { System.currentTimeMillis() - it.second < TITLE_CACHE_TTL_MS }
            ?.first?.let { return it }
        val meta = try {
            TmdbService.fetchMeta(tmdbId, type)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            null
        }
        val title = meta?.name?.takeIf { it.isNotBlank() }
            ?: throw CleanMissException("no title for tmdb=$tmdbId")
        val pair = title to meta.year?.take(4)
        titleMetaCache[key] = pair to System.currentTimeMillis()
        return pair
    }

    internal val LINK_HOST_RE = Regex("""links\.joshapp\.blog|mvlink\.blog""", RegexOption.IGNORE_CASE)

    internal suspend fun resolveBollyflix(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val (title, year) = titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val candidates = (listOfNotNull(Domains.base("bollyflix")) +
            listOf("https://new1.bollyflix.tours", "https://bollyflix.deal")).distinct()
        var base = ""
        var hits = emptyList<Pair<String, String>>()
        for (candidate in candidates) {
            val html = withTimeoutOrNull(12_000L) {
                catching {
                    app.get(
                        "$candidate/search/${enc(title)}/page/1/",
                        timeout = 12,
                        headers = okHeaders(candidate),
                    ).text
                }.getOrNull()
            }
            if (html.isNullOrBlank() || htmlLooksLikeChallenge(html)) continue
            val found = (titleHits(html, candidate) + posterHits(html, candidate))
                .distinctBy { it.first }
            if (found.isNotEmpty()) { base = candidate; hits = found; break }
            if (base.isBlank()) base = candidate
        }
        if (base.isBlank() || hits.isEmpty()) throw CleanMissException("no search hits")
        val seasonPosts = if (type != "movie" && season > 0) {
            hits.filter { seasonPackMatches(it.second, season) }
                .sortedBy { TitleMatch.titleDistance(title, it.second) }
                .map { it.first }
        } else emptyList()
        val posts = (seasonPosts + rankedPosts(hits, title, year)).distinct().take(6)
        if (posts.isEmpty()) throw CleanMissException("no title match")
        val result = firstSuccessParallel(posts, limit = posts.size.coerceAtMost(4)) { postUrl ->
            bollyflixTryPost(spec, postUrl, type, season, episode)
        }
        return result.orEmpty().distinctBy { it.url }
    }

    internal suspend fun bollyflixTryPost(
        spec: ServerSpec,
        postUrl: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream>? {
        val post = fetchText(postUrl, postUrl) ?: return null
        if (htmlLooksLikeChallenge(post)) return null
        val links = (headingAnchorHits(post, postUrl, BOLLY_GATEWAY_RE) + fileHostLinks(post, postUrl))
            .distinctBy { it.first }
        val selected = episodeOrSeason(links, { "${it.second} ${it.first}" }, type, season, episode).take(8)
        val out = mutableListOf<RawStream>()
        for ((href, label) in selected) {
            var pending = listOf(href to label)
            val expanded = LinkedHashMap<String, String>()
            repeat(3) {
                val next = mutableListOf<Pair<String, String>>()
                for ((url, tag) in pending) {
                    if (DIRECT_FILE_HOST_RE.containsMatchIn(url)) {
                        expanded.putIfAbsent(url, tag)
                        continue
                    }
                    if (!BOLLY_GATEWAY_RE.containsMatchIn(url)) continue
                    val page = fetchText(url, postUrl, timeoutSec = 10) ?: continue
                    for ((found, foundTag) in harvestBollyLinks(page, url)) {
                        if (DIRECT_FILE_HOST_RE.containsMatchIn(found)) expanded.putIfAbsent(found, tag.ifBlank { foundTag })
                        else if (BOLLY_GATEWAY_RE.containsMatchIn(found)) next += found to tag
                    }
                }
                pending = next.distinctBy { it.first }
                if (pending.isEmpty()) return@repeat
            }
            if (expanded.isEmpty()) continue
            val language = LinkNaming.languageLabel(label).ifBlank { releaseLanguageOf(label) }
            val size = normalizeSizeToken(label)
            out += hostStreams(spec, expanded.map { it.key to it.value }, label, postUrl, language, size)
                .filter { it.qualityHint <= 0 || it.qualityHint >= 720 }
            if (out.size >= MAX_FILE_LINKS) break
        }
        return out.takeIf { it.isNotEmpty() }?.distinctBy { it.url }
    }

    internal fun harvestBollyLinks(html: String, base: String): List<Pair<String, String>> {
        val text = html.replace("&amp;", "&")
        val doc = Jsoup.parse(text, base)
        val out = LinkedHashMap<String, String>()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("abs:href").trim().replace("&amp;", "&")
            if (!href.startsWith("http")) return@forEach
            if (!DIRECT_FILE_HOST_RE.containsMatchIn(href) && !BOLLY_GATEWAY_RE.containsMatchIn(href)) return@forEach
            out.putIfAbsent(href, a.text().trim())
        }
        Regex("""https?://[^\s"'<>\\]+""").findAll(text).forEach { m ->
            val href = m.value.trimEnd('"', '\'', ',', ';').replace("&amp;", "&")
            if (!href.startsWith("http")) return@forEach
            if (!DIRECT_FILE_HOST_RE.containsMatchIn(href) && !BOLLY_GATEWAY_RE.containsMatchIn(href)) return@forEach
            out.putIfAbsent(href, "")
        }
        return out.map { it.key to it.value }
    }


    internal suspend fun resolveMultimovies(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val (title, year) = titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val bases = (listOfNotNull(Domains.base("multimovies")) +
            listOf("https://m1.multimovies.courses", "https://multimovies.wtf")).distinct()
        var base = ""
        var hits = emptyList<Pair<String, String>>()
        for (candidate in bases) {
            val apiJson = withTimeoutOrNull(12_000L) {
                catching {
                    app.get("$candidate/api/search?q=${enc(title)}&limit=20", timeout = 12, headers = okHeaders(candidate)).text
                }.getOrNull()
            }
            val apiHits = apiJson?.takeIf { !htmlLooksLikeChallenge(it) }
                ?.let { multimoviesApiHits(it, candidate, type) }.orEmpty()
            if (apiHits.isNotEmpty()) { base = candidate; hits = apiHits; break }
            val html = withTimeoutOrNull(12_000L) {
                catching {
                    app.get("$candidate/search?q=${enc(title)}", timeout = 12, headers = okHeaders(candidate)).text
                }.getOrNull()
            }
            if (html.isNullOrBlank() || htmlLooksLikeChallenge(html)) continue
            val found = (titleHits(html, candidate) + ariaHits(html, candidate) + posterHits(html, candidate))
                .distinctBy { it.first }
            if (found.isNotEmpty()) { base = candidate; hits = found; break }
            if (base.isBlank()) base = candidate
        }
        if (base.isBlank() || hits.isEmpty()) throw CleanMissException("no search hits")
        val posts = rankedPosts(hits, title, year)
        if (posts.isEmpty()) throw CleanMissException("no title match")
        for (postUrl in posts.take(2)) {
            val post = fetchText(postUrl, base) ?: continue
            if (htmlLooksLikeChallenge(post)) continue
            val embeds = multimoviesEmbeds(post, postUrl).take(8)
            if (embeds.isEmpty()) continue
            val resolved = coroutineScope {
                embeds.map { embed ->
                    async {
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
                                GdMirrorResolver.resolve(
                                    ResolveContext(
                                        spec.copy(recordHealth = false), tmdbId, null, type, season, episode,
                                        ServerIdType.TMDB, tmdbId.toString(), "", "",
                                    ),
                                )
                            }.getOrDefault(emptyList())
                            else -> emptyList()
                        }
                        if (custom.isNotEmpty()) return@async custom
                        val embedSpec = spec.copy(
                            id = "mm-embed",
                            movieUrl = embed,
                            tvUrl = embed,
                            referer = postUrl,
                            isJsonApi = false,
                            timeoutSec = 15,
                            recordHealth = false,
                        )
                        runCatching {
                            withTimeoutOrNull(15_000L) {
                                StreamEngine.resolveOne(embedSpec, 0, null, type, season, episode, ServerIdType.TMDB)
                            }.orEmpty()
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
            val out = resolved.map {
                it.copy(serverId = spec.id, serverName = spec.name, mediaLabel = title)
            }.distinctBy { it.url }
            if (out.isNotEmpty()) return out.take(MAX_FILE_LINKS)
        }
        throw CleanMissException("no embeds")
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
        Regex("""https?://[^\s"'<>\\]+""").findAll(text).forEach { m ->
            val url = m.value.trimEnd('"', '\'', ',', ';').replace("&amp;", "&")
            if (url.startsWith("http") && MULTIMOVIES_EMBED_RE.containsMatchIn(url)) out[url] = Unit
        }
        return out.keys.toList()
    }


    internal suspend fun resolveLinkIndex(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val (title, year) = titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val bases = (listOfNotNull(Domains.base("hindmoviez")) +
            listOf("https://hindmovie.one")).distinct()
        val searchKey = "hindmoviez|$tmdbId|$type"
        var base = cachedSearchBase("hindmoviez").orEmpty()
        var hits = if (base.isNotBlank()) cachedSearchHits(searchKey).orEmpty() else emptyList()
        if (hits.isEmpty()) {
            val probed = withTimeoutOrNull(14_000L) {
                coroutineScope {
                    bases.map { candidate -> async {
                        candidate to fetchText("$candidate/?s=${enc(title)}", candidate, timeoutSec = 8)
                    } }.awaitAll()
                }
            }
            val found = probed?.firstOrNull { (candidate, html) ->
                html.let { it != null && titleHits(it, candidate).isNotEmpty() }
            }
            if (found != null) {
                base = found.first
                hits = titleHits(found.second.orEmpty(), base)
            } else {
                val fallback = probed?.firstOrNull { it.second != null }
                    ?: throw CleanMissException("no search answer")
                base = fallback.first
                hits = titleHits(fallback.second.orEmpty(), base)
            }
            rememberSearchBase("hindmoviez", base)
            rememberSearchHits(searchKey, hits)
        }
        val posts = rankedHits(hits, title, year)
        if (posts.isEmpty()) throw CleanMissException("no match")
        val result = withTimeoutOrNull(20_000L) {
            firstSuccessParallel(posts, limit = 3) { postUrl ->
                linkIndexTryPost(spec, base, postUrl, type, season, episode)
            }
        }
        if (result != null) return result.distinctBy { it.url }
        throw CleanMissException("no file links")
    }

    internal suspend fun linkIndexTryPost(
        spec: ServerSpec,
        base: String,
        postUrl: String,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream>? {
        val post = fetchText(postUrl, base) ?: return null
        val links = episodeOrSeason(
            headingAnchorHits(post, postUrl, LINK_HOST_RE),
            { "${it.second} ${it.first}" }, type, season, episode,
        ).take(4)
        val out = mutableListOf<RawStream>()
        for ((href, label) in links) {
            val linkPage = fetchText(href, postUrl) ?: continue
            val name = HTML_TITLE.find(linkPage)?.groupValues?.get(1)?.trim().orEmpty()
            val doc = Jsoup.parse(linkPage, href)
            val boldb = doc.select("a[href]")
                .firstOrNull { it.attr("href").contains("boldb.site/?id=") }
                ?.attr("href")
            val hshare = doc.select("a[href]")
                .firstOrNull { it.attr("href").contains("hshare.lol/?id=") }
                ?.attr("abs:href")
            val hosts = if (boldb != null) {
                val rawId = java.net.URLDecoder.decode(boldb.substringAfter("id=", ""), "UTF-8")
                val token = Base64Kit.encode(rawId.toByteArray(Charsets.UTF_8))
                    .trimEnd('=').replace('+', '-').replace('/', '_')
                val filePage = fetchText("https://boldb.site/dl/$token", "https://boldb.site/")
                filePage?.let { fileHostLinks(it, "https://boldb.site/") }.orEmpty()
            } else if (hshare != null) {
                val mirror = fetchText(hshare, href) ?: continue
                fileHostLinks(mirror, hshare)
            } else {
                fileHostLinks(linkPage, href)
            }
            if (hosts.isEmpty()) continue
            val language = LinkNaming.languageLabel(label).ifBlank { releaseLanguageOf(name) }
            val size = normalizeSizeToken(label).ifBlank { normalizeSizeToken(name) }
            val ref = if (boldb != null) "https://boldb.site/" else hshare ?: href
            out += hostStreams(spec, hosts, label.ifBlank { name }, ref, language, size)
        }
        return pruneDeadStreams(out).takeIf { it.isNotEmpty() }
    }

    internal suspend fun resolveRotatorFiles(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val (title, year) = titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val base = Domains.base("hdhub4u") ?: "https://new8.hdhub4u.cl"
        val search = fetchText("$base/search/${enc(title).replace("+", "%20")}/", base)
            ?: throw CleanMissException("no search answer")
        val posts = rankedHits(ariaHits(search, base), title, year)
        if (posts.isEmpty()) throw CleanMissException("no match")
        val out = mutableListOf<RawStream>()
        for (postUrl in posts) {
            val post = fetchText(postUrl, base) ?: continue
            if (!hubPostYearOk(post, year)) continue
            val anchors = Jsoup.parse(post, postUrl).select("a[href]").mapNotNull { a ->
                val href = a.attr("abs:href").trim()
                if (!HUB_GATEWAY_HOST_ALT.containsMatchIn(href)) {
                    return@mapNotNull null
                }
                href to a.text().trim()
            }.filter { !it.second.contains("watch", ignoreCase = true) }.distinctBy { it.first }
            val links = episodeOrSeason(anchors, { "${it.second} ${it.first}" }, type, season, episode)
                .sortedByDescending { releaseHeightOf(it.second) }
                .take(8)
            val language = releaseLanguageOf(post)
            for ((href, label) in links) {
                val hosts = if (href.contains("greenmotors", ignoreCase = true)) {
                    val gateway = fetchText(href, postUrl) ?: continue
                    val archive = rotatorTarget(gateway)
                        ?: jsRedirectTarget(gateway)?.let { relUrl(href, it) }
                        ?: continue
                    val archivePage = fetchText(archive, href) ?: continue
                    fileHostLinks(archivePage, archive)
                } else {
                    listOf(href to label)
                }
                out += hostStreams(
                    spec, hosts, label, postUrl,
                    releaseLanguageOf(label).ifBlank { language }, normalizeSizeToken(label),
                )
            }
            if (out.isNotEmpty()) return out.distinctBy { it.url }
        }
        throw CleanMissException("no file links")
    }

    internal suspend fun resolveRecoverFiles(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val (title, year) = titleYear(tmdbId, type)
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        val base = Domains.base("moviesdrive") ?: "https://new2.moviesdrive.cyou"
        val search = fetchText("$base/search/${enc(title)}/", base)
            ?: throw CleanMissException("no search answer")
        val posts = rankedHits(posterHits(search, base), title, year)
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
            val links = episodeOrSeason(
                headingAnchorHits(post, postUrl, Regex("""mdrive\.lol/archive|search-recover""", RegexOption.IGNORE_CASE)),
                { "${it.second} ${it.first}" }, type, season, episode,
            ).take(6)
            val language = releaseLanguageOf(post)
            for ((href, label) in links) {
                if (archiveRe.containsMatchIn(href)) {
                    val archive = fetchText(href, postUrl) ?: continue
                    val hosts = fileHostLinks(archive, href)
                    out += hostStreams(spec, hosts, label, href, language, normalizeSizeToken(label))
                    if (out.isNotEmpty()) return out.distinctBy { it.url }
                    continue
                }
                val token = Regex("""from_ac=([^&]+)""").find(href)?.groupValues?.get(1) ?: continue
                val apiBase = ORIGIN.find(href)?.value
                    ?: Domains.base("hubcloud") ?: "https://hubcloud.ist"
                val quality = qualityText(label)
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
                        val fileQuality = qualityText(file)
                        if (quality.isNotBlank() && fileQuality.isNotBlank() &&
                            releaseHeightOf(quality) > 0 && releaseHeightOf(fileQuality) != releaseHeightOf(quality)
                        ) continue
                        val url = hit.optString("url")
                        if (!url.startsWith("http")) continue
                        val hosts = hubDriveFiles(url, postUrl).map { (u, q, fileLang) ->
                            u to listOf(q, fileLang).filter { it.isNotBlank() }.joinToString(" ")
                        }
                        out += hostStreams(
                            spec, hosts, label.ifBlank { file }, postUrl,
                            releaseLanguageOf(file).ifBlank { language }, normalizeSizeToken(label),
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
        limit: Int = MAX_FILE_LINKS,
    ): List<RawStream> {
        val out = mutableListOf<RawStream>()
        val gateways = links.filter { HUB_GATEWAY_HOST_ALT.containsMatchIn(it) }
        for (gateway in gateways) {
            val files = hubDriveFiles(gateway, referer)
            for ((url, q, fileLang) in files) {
                val qText = q.ifBlank { HUB_QUALITY.find(qualityLabel)?.value ?: qualityLabel }
                val fileAudio = LinkNaming.languageLabel(fileLang)
                val label = LinkNaming.richerLanguageLabel(fileAudio, audio)
                out += RawStream(
                    spec.id,
                    listOf(spec.name, qualityText(qText.ifBlank { qualityLabel }))
                        .filter { it.isNotBlank() }.joinToString(" "),
                    url,
                    url.contains(".m3u8", ignoreCase = true),
                    ORIGIN.find(gateway)?.value ?: spec.referer,
                    releaseHeightOf(qText.ifBlank { qualityLabel }),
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

    /**
     * Keeps only streams whose URLs currently answer 2xx/3xx/206; drops 4xx/5xx
     * and probe timeouts so the player is not handed dead links (bad IO errors).
     */
    internal suspend fun pruneDeadStreams(streams: List<RawStream>): List<RawStream> {
        if (streams.size <= 1) return streams
        val gate = Semaphore(4)
        return coroutineScope {
            streams.map { raw -> async {
                gate.acquire()
                try {
                    val alive = withTimeoutOrNull(4_000L) {
                        HttpKit.aliveCheck(raw.url, raw.referer, raw.extraHeaders) != false
                    } ?: false
                    raw to alive
                } finally { gate.release() }
            } }.awaitAll().filter { it.second }.map { it.first }
        }
    }

    internal data class ApiDownloadRow(
        val file: String,
        val height: Int,
        val size: String,
        val languages: String,
        val token: String,
    )

    internal fun apiDownloadRows(json: String?): List<ApiDownloadRow> {
        if (json.isNullOrBlank()) return emptyList()
        val root = catching { org.json.JSONObject(json) }.getOrNull() ?: return emptyList()
        val rows = root.optJSONArray("rows") ?: return emptyList()
        val out = mutableListOf<ApiDownloadRow>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val token = row.optString("token").trim()
            if (token.isBlank()) continue
            val file = row.optString("file").trim()
            val height = releaseHeightOf(row.optString("quality"))
            if (height > 0 && height < 720) continue
            val size = row.optString("size").trim()
            val langs = row.optJSONArray("languages")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.orEmpty().joinToString(", ")
            out += ApiDownloadRow(file, height, size, langs, token)
        }
        return out
    }

    internal suspend fun resolveApiDownloads(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val url = if (type == "movie") ServerFarm.buildMovieUrl(spec, tmdbId.toString())
        else ServerFarm.buildTvUrl(spec, tmdbId.toString(), season, episode)
        val json = fetchText(url, spec.referer, timeoutSec = 10) ?: throw CleanMissException("no api answer")
        val rows = apiDownloadRows(json)
            .filter { it.height >= 720 }
            .sortedByDescending { it.height }
            .take(MAX_FILE_LINKS)
        if (rows.isEmpty()) throw CleanMissException("no download rows")
        val out = mutableListOf<RawStream>()
        for (row in rows.take(4)) {
            val t = java.net.URLEncoder.encode(row.token, "UTF-8")
            var direct = ""
            repeat(2) { attempt ->
                if (direct.isNotBlank()) return@repeat
                val reply = fetchText("${spec.referer}api/downloads/file?t=$t", spec.referer, timeoutSec = 6)
                val found = catching { org.json.JSONObject(reply.orEmpty()) }.getOrNull()
                    ?.optString("url").orEmpty().trim()
                if (found.startsWith("http")) direct = found
                else if (attempt == 0) delay(250)
            }
            if (direct.isBlank()) continue
            val audio = LinkNaming.languageLabel(row.languages)
            out += RawStream(
                spec.id,
                listOf(spec.name, "${row.height}p").joinToString(" "),
                direct,
                direct.contains(".m3u8", ignoreCase = true),
                ORIGIN.find(direct)?.value ?: spec.referer,
                row.height,
                audioPriority = when {
                    audio.contains(',') || audio == "Multi" -> 2
                    audio.startsWith("Hindi") -> 4
                    else -> 1
                },
                audioLabel = audio,
                sizeLabel = row.size,
                mediaLabel = row.file,
            )
        }
        if (out.isEmpty()) throw CleanMissException("no resolved file urls")
        return out
    }

    internal suspend fun resolveMovies4u(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        if (type != "movie" && (season <= 0 || episode <= 0)) {
            throw CleanMissException("tv request without season/episode")
        }
        return withTimeoutOrNull(20_000L) {
            val (title, year) = titleYear(tmdbId, type)
            fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
            val bases = (listOfNotNull(Domains.base("movies4u")) +
                listOf("https://new9.movies4u.garden", "https://new8.movies4u.garden"))
                .map { it.trimEnd('/') }
                .filter { it.contains("movies4u", ignoreCase = true) }
                .distinct()
            val searchKey = "movies4u|$tmdbId|$type"
            var base = cachedSearchBase("movies4u").orEmpty()
            var hits = if (base.isNotBlank()) cachedSearchHits(searchKey).orEmpty() else emptyList()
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
                rememberSearchBase("movies4u", base)
                rememberSearchHits(searchKey, hits)
            }
            val posts = rankedPosts(hits, title, year)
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
        val postTitle = (HTML_TITLE.find(post)?.groupValues?.get(1)?.trim().orEmpty())
            .ifBlank { hits.firstOrNull { it.first == postUrl }?.second.orEmpty() }
        val postYear = TitleMatch.parseYear(postTitle)
        if (!postYearMatches(expectedYear, postYear, type)) return null
        val groups = m4uGroups(post, postUrl).filter { releaseHeightOf(it.heading) >= 720 }
        if (groups.isEmpty()) return null
        val postAudio = LinkNaming.languageLabel(postTitle)
        val out = mutableListOf<RawStream>()
        val linksPageCache = mutableMapOf<String, List<FileGroup>>()
        if (type == "movie") {
            for (group in groups.sortedByDescending { releaseHeightOf(it.heading) }.take(3)) {
                val audio = groupAudioLabel(group.heading, postAudio)
                val size = normalizeSizeToken(group.heading)
                val direct = group.links.filter { HUB_GATEWAY_HOST_ALT.containsMatchIn(it) }
                val targets = if (direct.isNotEmpty()) {
                    listOf(direct)
                } else {
                    val linksPageUrl = group.links.firstOrNull() ?: continue
                    // Every quality on a movie post points at the same links page; fetch once.
                    val fileGroups = linksPageCache[linksPageUrl] ?: m4uGroups(
                        fetchText(linksPageUrl, postUrl, timeoutSec = 10) ?: continue,
                        linksPageUrl,
                    ).also { linksPageCache[linksPageUrl] = it }
                    val height = releaseHeightOf(group.heading)
                    val exact = fileGroups.firstOrNull {
                        size.isNotBlank() && normalizeSizeToken(it.heading) == size
                    }
                    val target = exact
                        ?: fileGroups.filter { releaseHeightOf(it.heading) == height }.firstOrNull()
                        ?: fileGroups.sortedByDescending { releaseHeightOf(it.heading) }.firstOrNull()
                        ?: continue
                    listOf(target.links)
                }
                for (links in targets) {
                    out += fileLinksFor(spec, links, postUrl, audio, group.heading, size)
                }
                if (out.size >= MAX_FILE_LINKS) break
            }
        } else {
            val chosenList = groups.filter { seasonPackMatches(it.heading, season) }
                .sortedByDescending { releaseHeightOf(it.heading) }
                .take(3)
            for (chosen in chosenList) {
                val audio = groupAudioLabel(chosen.heading, postAudio)
                val size = normalizeSizeToken(chosen.heading)
                val direct = chosen.links.filter { HUB_GATEWAY_HOST_ALT.containsMatchIn(it) }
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
                            if (out.size >= MAX_FILE_LINKS) break
                        }
                    }
                }
                if (out.size >= MAX_FILE_LINKS) break
            }
        }
        return pruneDeadStreams(out).takeIf { it.isNotEmpty() }
    }

    internal val FSL_SEEDS = listOf(
        Triple("vegamovies", "https://vegamovies.latino", "https://new1.vegamovies.lease"),
        Triple("rogmovies", "https://rogmovies.beauty", "https://rogmovies.one"),
    )

    internal suspend fun fslSeeds(): List<Triple<String, String, String?>> {
        val remote = listOf("vegamovies", "rogmovies").mapNotNull { key ->
            Domains.base(key)?.let { Triple(key, it, null) }
        }
        return (remote + FSL_SEEDS).distinctBy { it.first }
    }
    internal const val FSL_LANDING_PROBE = "/?re=vg&t=2"
    internal val fslBaseCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    internal const val SEARCH_CACHE_TTL_MS = 15 * 60 * 1000L
    internal val searchBaseCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    internal val searchHitsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<List<Pair<String, String>>, Long>>()

    internal fun cachedSearchBase(family: String): String? =
        searchBaseCache[family]?.takeIf { System.currentTimeMillis() - it.second < SEARCH_CACHE_TTL_MS }?.first

    internal fun rememberSearchBase(family: String, base: String) {
        searchBaseCache[family] = base to System.currentTimeMillis()
    }

    internal fun cachedSearchHits(key: String): List<Pair<String, String>>? =
        searchHitsCache[key]?.takeIf { System.currentTimeMillis() - it.second < SEARCH_CACHE_TTL_MS }?.first

    internal fun rememberSearchHits(key: String, hits: List<Pair<String, String>>) {
        if (hits.isNotEmpty()) searchHitsCache[key] = hits to System.currentTimeMillis()
    }


    internal fun fslIsLanding(html: String): Boolean =
        html.contains("qikly.pro/host") || html.contains("id=\"stx\"")

    internal fun fslDomainPick(html: String, family: String): String? =
        Regex("""https?://[a-z0-9.\-]*$family\.[a-z]{2,10}""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.value.lowercase() }
            .filterNot { it.contains("apk") || it.endsWith(".cfd") }
            .groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key

    internal suspend fun fslGet(url: String, timeoutSec: Long = 12): Pair<String, String>? {
        val res = withTimeoutOrNull(timeoutSec * 1000L) {
            catching { app.get(url, timeout = timeoutSec, headers = okHeaders(url)) }.getOrNull()
        } ?: return null
        return res.text to res.url
    }

    internal suspend fun fslLive(seed: String, bootstrap: String?): Pair<String, String>? {
        val (html0, url0) = fslGet(seed, 10)
            ?: (bootstrap?.let { fslGet(it, 10) } ?: return null)
        if (!fslIsLanding(html0)) return html0 to url0
        val origin = ORIGIN.find(url0)?.value ?: return null
        val probed = fslGet(origin + FSL_LANDING_PROBE, 12) ?: return null
        return if (fslIsLanding(probed.first)) null else probed
    }

    internal suspend fun fslBase(family: String, seed: String, bootstrap: String?): String? {
        fslBaseCache[family]?.let { (cached, at) ->
            if (System.currentTimeMillis() - at < 30 * 60_000L) return cached
        }
        val live = fslLive(seed, bootstrap)
        val liveBase = live?.let { (html, url) ->
            val origin = ORIGIN.find(url)?.value ?: url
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

    internal val FSL_GATEWAY_LINK = Regex(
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
                el.tagName().matches(HEADING_TAG) -> {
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

    internal val SERVER_LABEL_ACTION =
        Regex("""(?i)^(?:download|file|watch|play|get|stream|online)\b""")
    internal val SERVER_LABEL_TRAILING = Regex("""(?i)\s*\bserver\b\s*$""")

    internal fun fslServerLabel(tag: String?, fallback: String): String {
        val label = tag?.trim().orEmpty()
        if (label.isBlank()) return fallback
        if (LinkNaming.languageLabel(label, includeCodes = false).isNotBlank()) return fallback
        if (SERVER_LABEL_ACTION.containsMatchIn(label)) return fallback
        if (QUALITY_TEXT_RE.containsMatchIn(label)) return fallback
        return label.replace(SERVER_LABEL_TRAILING, "").trim().ifBlank { fallback }
    }

    internal data class GatewayLinks(val fastdl: List<String>, val cloud: List<String>)

    internal val FASTDL_LINK =
        Regex("""https?://fastdl\.[a-z]{2,10}/embed(?:\.php)?\?download=[A-Za-z0-9_\-]+""", RegexOption.IGNORE_CASE)
    internal val VCLOUD_LINK = Regex("""https?://vcloud\.[a-z]{2,10}/[A-Za-z0-9_\-]{6,}""")

    internal fun gatewayLinksOf(html: String): GatewayLinks {
        val normalized = html.replace("\\/", "/")
        val fastdl = FASTDL_LINK.findAll(normalized).map { it.value }.distinct().toList()
        val vcloud = VCLOUD_LINK.findAll(html).map { it.value }.distinct().toList()
        return GatewayLinks(fastdl, vcloud)
    }

    internal fun vcloudPageMatchesEpisode(pageTitle: String, type: String, season: Int, episode: Int): Boolean {
        if (type != "tv" || season <= 0 || episode <= 0) return true
        val tagged = VCLOUD_EPISODE_TAG.containsMatchIn(pageTitle)
        return !tagged || episodeMatches(pageTitle, season, episode)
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
        val url = healHost(vcloudUrl, "vcloud")
        val page = withTimeoutOrNull(15_000L) {
            catching { app.get(url, timeout = 15, headers = okHeaders(referer)).text }.getOrNull()
        } ?: return emptyList()
        val pageTitle = HTML_TITLE.find(page)?.groupValues?.get(1)?.trim().orEmpty()
        if (isArchiveUrl(pageTitle) || pageTitle.contains("complete season", ignoreCase = true)) return emptyList()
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
                val origin = ORIGIN.find(tokenUrl)?.value ?: continue
                "$origin${if (raw.startsWith('/')) raw else "/$raw"}"
            }
            if (isArchiveUrl(abs)) continue
            if (R2_HOST.containsMatchIn(abs) && seen.add(abs)) {
                out += abs to label.take(20)
            }
        }
        for (gpdl in GPDL_URL.findAll(token).map { it.value }.distinct()) {
            for ((direct, quality, _) in hubDriveFiles(gpdl, tokenUrl)) {
                if (seen.add(direct)) out += direct to quality
            }
        }
        return out
    }

    internal fun vcloudDoubleAtob(blob: String): String? {
        val inner = b64Text(blob.trim()) ?: return null
        return b64Text(inner.trim())
    }

    internal fun headingSizeOf(heading: String): String {
        HEADING_SIZE.find(heading)?.let { return normalizeSizeToken(it.groupValues[1]).replace("/ZIP", "") }
        return normalizeSizeToken(heading)
    }

    internal suspend fun resolveFsl(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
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
                val groups = episodeOrSeason(
                    fslGroups(post), { it.heading }, type, season, episode,
                ).sortedByDescending { releaseHeightOf(it.heading) }
                for (group in groups.take(4)) {
                    val size = headingSizeOf(group.heading)
                    val priorityLang = releaseLanguageOf(group.heading)
                    val lang = LinkNaming.languageLabel(group.heading).ifBlank { priorityLang }
                    val priority = when (priorityLang) {
                        "Hindi" -> 4
                        "Multi" -> 2
                        else -> 1
                    }
                    val qText = HUB_QUALITY.find(group.heading)?.value.orEmpty()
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
                                    ORIGIN.find(url)?.value,
                                    releaseHeightOf(qText.ifBlank { group.heading }),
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
                    if (out.size >= MAX_FILE_LINKS) break
                }
                if (out.isNotEmpty()) break
            }
            if (out.isNotEmpty()) break
        }
        if (out.isEmpty()) throw CleanMissException("no fast file links")
        return out
    }
    internal val ORIGIN = Regex("""^https?://[^/]+""")
    internal val MULTI_WORD = Regex("""\b(MULTI|DUAL|DUBBED)\b""")
    internal val FOUR_K_WORD = Regex("""\b4K\b""")
    internal val HUB_OTHER_LANG =
        Regex("""english|dual|multi|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|urdu|japanese|korean|chinese""")
    internal val ARCHIVE_URL = Regex("""\.(?:zip|rar|7z|tar|gz)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
    internal val BTN_CLASS = Regex("""\bbtn\b""")
    internal val PIXELDRAIN_PAGE =
        Regex("""(?i)(https?://pixeldrain\.[a-z.]+)/(?:api/file|u)/([A-Za-z0-9_\-]+)""")
    internal val PIXELDRAIN_SHORT = Regex("""pixeldrain\.[a-z]+/u/([a-zA-Z0-9]+)""")
    internal val GDSHINE_SHORT = Regex("""gdshine\.[a-z.]+/s/([A-Za-z0-9_\-]+)""", RegexOption.IGNORE_CASE)
    internal val GOOGLE_VIDEO =
        Regex("""(https?://video-downloads\.googleusercontent\.com/[^"'\s<>]+)""")
    internal val TOKEN_URL_ABS = Regex("""https?://[^"' ]*?(?:hubcloud|hubdrive)\.php\?[^"' ]+""")
    internal val TOKEN_URL_REL = Regex("""(?:hubcloud|hubdrive)\.php\?[^"' ]+""")
    internal val FILE_HOST_RE =
        Regex("""(?i)(hubcloud|hubdrive|gdflix|gdshine|hubcdn|pixeldrain|fastdlserver|linksmod|busycdn|instadl|drivebot|workers\.dev/0:|\.mkv|\.mp4|\.m3u8)""")
    internal val DIRECT_FILE_HOST_RE =
        Regex("""(?i)(busycdn\.instadl|instadl\.|drivebot\.sbs|\.(?:mkv|mp4|m3u8)(?:[?#]|$))""")
    internal val BOLLY_GATEWAY_RE =
        Regex("""(?i)(fastdlserver|linksmod|gdflix|hubcloud|hubdrive|gdshine|pixeldrain)""")
    internal val MULTIMOVIES_EMBED_RE =
        Regex("""(?i)(vidrift|vidbolt|vidout|modiplay|iqsmartgames|2embed|vidsrc|streamtape|filemoon|mixdrop|upcloud|streamwish|dood|moviesnexus)""")
    internal val QUALITY_TEXT_RE = Regex("""(?i)\b(2160p|1440p|1080p|720p|480p|4k)\b""")
    internal val HUB_LANG_RE =
        Regex("""(?i)\b(hindi|english|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|dual|multi)\b""")
    internal val DOWNLOAD_HEADING = Regex(
        """(?i)(\d{3,4}p\b|4K|\d+(?:\.\d+)?\s?(?:GB|MB)|/ZiP|/ZIP|\bZIP\b|Batch|Season\s*\d|\bPack\b|DUAL\s*[- ]?AUDIO|HINDI|TAMIL|TELUGU|\bEP(?:\.|ISODE)?\s*\d|S\d{1,2}[\s._-]?E\d{1,3})""",
    )
    internal val VCLOUD_BTN = Regex(
        """<a\b[^>]*href="([^"]+)"[^>]*>\s*(?:<[^>]+>\s*)*([^<]*(?:Download|Server|File)[^<]*)(?:<[^>]+>\s*)*</a>""",
        RegexOption.IGNORE_CASE,
    )
    internal val VCLOUD_ATOB = Regex(
        """var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([A-Za-z0-9+/=]{16,})['"]\s*\)\s*\)""",
    )
    internal val BRACKET_LABEL = Regex("""\[([^\]]+)]""")
    internal val R2_HOST = Regex("""(r2\.cloudflarestorage\.com|r2\.dev)""", RegexOption.IGNORE_CASE)
    internal val GPDL_URL =
        Regex("""https?://[^"' ]*gpdl[^"' ]*hubcloud[^"' ]+""", RegexOption.IGNORE_CASE)
    internal val VIDEO_EXT = Regex("""(?i)\.(?:mkv|mp4|m3u8)(?:[?#]|$)""")
    internal val TAGGED_SEASON = Regex("""(?i)\bS\d{1,2}\b|\bSeason\s*\d""")
    internal val HUB_QUALITY = Regex("""\b(2160p|1440p|1080p|720p|480p|4k)\b""", RegexOption.IGNORE_CASE)
    internal val NON_CONTENT_PATH = Regex("""/(category|tag|author|page|feed|search)/""", RegexOption.IGNORE_CASE)
    internal val NON_CONTENT_PATH_BASIC = Regex("""/(category|tag|author|page|search)/""", RegexOption.IGNORE_CASE)
    internal val HEADING_TAG = Regex("""h[1-6]""")
    internal val OG_TITLE = Regex("""<meta\s+property="og:title"\s+content="([^"]+)"""", RegexOption.IGNORE_CASE)
    internal val HTML_TITLE = Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE)
    internal val HUB_GATEWAY_HOST = Regex("""greenmotors|hubcloud|hubdrive""", RegexOption.IGNORE_CASE)
    internal val HUB_GATEWAY_HOST_ALT = Regex("""greenmotors|hubcdn|hubdrive|hubcloud""", RegexOption.IGNORE_CASE)
    internal val SIZE_TOKEN = Regex("""\d+(?:\.\d+)?\s?(?:GB|MB)""", RegexOption.IGNORE_CASE)
    internal val VCLOUD_EPISODE_TAG = Regex("""(?i)\bS\d{1,2}[\s._-]?E\d{1,3}\b""")
    internal val HEADING_SIZE = Regex(
        """\[\s*(\d+(?:\.\d+)?\s*(?:GB|MB)(?:/E\b|/EP\b|/ZiP|/ZIP)?)\s*]""",
        RegexOption.IGNORE_CASE,
    )

    internal const val MAX_FILE_LINKS = 15
}
