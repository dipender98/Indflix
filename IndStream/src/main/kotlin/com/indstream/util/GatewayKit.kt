package com.indstream.util

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

import com.indstream.shared.CleanMissException
import com.indstream.Domains
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TitleMatch
import com.indstream.catalog.TmdbService

internal object GatewayKit {

    internal fun releaseLanguageOf(text: String?): String {
        val raw = text.orEmpty()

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

    internal fun rankedHits(
        hits: List<Pair<String, String>>,
        title: String,
        year: String?,
        limit: Int = 2,
    ): List<String> {
        val y = year?.toIntOrNull()
        return hits.map { it to TitleMatch.titleDistance(title, it.second) }
            .filter { (hit, _) -> TitleMatch.isRelevant(title, hit.second, y, TitleMatch.parseYear(hit.second)) }
            .sortedWith(
                compareByDescending<Pair<Pair<String, String>, Double>> { hit ->
                    if (y != null && TitleMatch.parseYear(hit.first.second) == y) 1 else 0
                }.thenByDescending { it.second }
            )
            .map { it.first.first }
            .take(limit)
    }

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
        GOOGLE_VIDEO.find(html)?.groupValues?.get(1)?.let { raw ->
            return decodeRedirect(raw)
        }
        finalUrl.substringAfter("dl.php?link=", "")
            .takeIf { it.startsWith("http") }?.let { raw ->
                return decodeRedirect(raw)
            }
        return redirectTargetOf(finalUrl)
    }

    private fun decodeRedirect(raw: String): String? = runCatching {
        java.net.URLDecoder.decode(raw.replace("&amp;", "&"), "UTF-8")
    }.getOrNull()?.takeIf { it.startsWith("http") }

    internal fun redirectTargetOf(url: String): String? {
        val marker = when {
            url.contains("?url=") -> "?url="
            url.contains("&url=") -> "&url="
            else -> return null
        }
        val raw = url.substringAfter(marker).substringBefore('#').trim()
        val decoded = if (raw.contains("%3a", true) || raw.contains("%2f", true)) {
            runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
        } else {
            raw
        }
        return decoded.takeIf { it.startsWith("http") }
    }

    internal suspend fun unwrapFileRedirect(url: String, referer: String?): String? {
        if (!REDIRECTOR_HOST.containsMatchIn(url)) return url
        val res = withTimeoutOrNull(12_000L) {
            catching {
                app.get(
                    url, timeout = 12,
                    headers = okHeaders(referer) + mapOf("Range" to "bytes=0-0"),
                )
            }.getOrNull()
        } ?: return if (url.contains("drivebot", true)) null else url
        val finalUrl = res.url
        googleVideoLink("", finalUrl)?.let { return it }
        if (finalUrl.contains("googleusercontent", true)) return finalUrl
        val contentType = res.headers["Content-Type"].orEmpty()
        if (contentType.contains("html", true)) {
            val text = catching { res.text }.getOrNull().orEmpty()
            googleVideoLink(text, finalUrl)?.let { return it }
        }
        return url
    }

    internal fun pixeldrainDirect(url: String): String? {
        val m = PIXELDRAIN_PAGE.find(url) ?: return null
        return "${m.groupValues[1]}/api/file/${m.groupValues[2]}"
    }

    internal fun gdflixMirrorLinks(html: String, finalUrl: String): List<String> {
        googleVideoLink(html, finalUrl)?.let { return listOf(it) }
        val doc = Jsoup.parse(html, finalUrl)
        val out = ArrayList<String>()
        for (a in doc.select("a[href]")) {
            var href = a.attr("abs:href").trim()
            if (!href.startsWith("http") || isArchiveUrl(href)) continue
            if (href.contains("/login") || href.contains("t.me") || href.contains("/tg/")) continue
            if (!GDFLIX_MIRROR_HOST.containsMatchIn(href) && !VIDEO_EXT.containsMatchIn(href)) continue
            pixeldrainDirect(href)?.let { href = it }
            out.add(href)
        }
        return out.distinct()
    }

    internal suspend fun gdflixFiles(url: String, referer: String): List<Triple<String, String, String>> {
        val res = withTimeoutOrNull(12_000L) {
            catching { app.get(url, timeout = 12, headers = okHeaders(referer)) }.getOrNull()
        } ?: return emptyList()
        if (res.text.isBlank()) return emptyList()
        val mirrors = gdflixMirrorLinks(res.text, res.url).take(MAX_FILE_LINKS)
        return coroutineScope {
            mirrors.map { u ->
                async { unwrapFileRedirect(u, referer) ?: u }
            }.awaitAll().distinct().map { u -> Triple(u, qualityText(u), "") }
        }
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
        val perHost = coroutineScope {
            hosts.map { (host, hostLabel) ->
                async { resolveHost(spec, host, hostLabel, label, referer, language, size) }
            }.awaitAll()
        }
        return perHost.flatten()
    }

    private suspend fun resolveHost(
        spec: ServerSpec,
        host: String,
        hostLabel: String,
        label: String,
        referer: String,
        language: String,
        size: String,
    ): List<RawStream> {
        val out = mutableListOf<RawStream>()
        val richLangs = (LinkNaming.languageNames(hostLabel) + LinkNaming.languageNames(label))
            .distinct()
        val hostLang = if (richLangs.isNotEmpty()) richLangs.joinToString(", ")
            else releaseLanguageOf(hostLabel).ifBlank { language }
        val pixeldrain = pixeldrainDirect(host)
        if (pixeldrain != null) {
            out += rawFile(spec, label.ifBlank { hostLabel }, pixeldrain, referer, hostLang, size)
            return out
        }
        if (host.contains("gdshine.", ignoreCase = true)) {
            val stream = gdshineStream(host, referer) ?: return out
            out += rawFile(
                spec, label.ifBlank { stream.second }, stream.first, referer, hostLang, size,
            )
            return out
        }
        if (host.contains("gdflix", ignoreCase = true)) {
            for ((url, quality, fileLang) in gdflixFiles(host, referer)) {
                out += rawFile(
                    spec, label.ifBlank { quality }, url, referer,
                    fileLang.ifBlank { hostLang }, size,
                )
            }
            return out
        }
        if (VIDEO_EXT.containsMatchIn(host) || DIRECT_FILE_HOST_RE.containsMatchIn(host) ||
            GOOGLE_VIDEO.containsMatchIn(host)
        ) {
            val direct = unwrapFileRedirect(host, referer) ?: return out
            out += rawFile(spec, label.ifBlank { hostLabel }, direct, referer, hostLang, size)
            return out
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
        Regex("""(?i)\bS0?$season(?!\d)(?!\s*[._-]?E\d)""").containsMatchIn(text) ||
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

    internal val ORIGIN = Regex("""^https?://[^/]+""")
    internal val MULTI_WORD = Regex("""\b(MULTI|DUAL|DUBBED)\b""")
    internal val FOUR_K_WORD = Regex("""\b4K\b""")
    internal val ARCHIVE_URL = Regex("""\.(?:zip|rar|7z|tar|gz)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
    internal val BTN_CLASS = Regex("""\bbtn\b""")
    internal val PIXELDRAIN_PAGE =
        Regex("""(?i)(https?://pixeldrain\.[a-z.]+)/(?:api/file|u)/([A-Za-z0-9_\-]+)""")
    internal val PIXELDRAIN_SHORT = Regex("""pixeldrain\.[a-z]+/u/([a-zA-Z0-9]+)""")
    internal val GDSHINE_SHORT = Regex("""gdshine\.[a-z.]+/s/([A-Za-z0-9_\-]+)""", RegexOption.IGNORE_CASE)
    internal val GDFLIX_MIRROR_HOST = Regex("""(?i)(instadl|busycdn|pixeldrain|workers\.dev|r2\.dev)""")
    internal val REDIRECTOR_HOST = Regex("""(?i)(instadl|busycdn|drivebot\.sbs)""")
    internal val GOOGLE_VIDEO =
        Regex("""(https?://video-downloads\.googleusercontent\.com/[^"'\s<>]+)""")
    internal val TOKEN_URL_ABS = Regex("""https?://[^"' ]*?(?:hubcloud|hubdrive)\.php\?[^"' ]+""")
    internal val TOKEN_URL_REL = Regex("""(?:hubcloud|hubdrive)\.php\?[^"' ]+""")
    internal val FILE_HOST_RE =
        Regex("""(?i)(hubcloud|hubdrive|gdflix|gdshine|hubcdn|pixeldrain|fastdlserver|linksmod|busycdn|instadl|drivebot|workers\.dev/0:|\.mkv|\.mp4|\.m3u8)""")
    internal val DIRECT_FILE_HOST_RE =
        Regex("""(?i)(busycdn\.instadl|instadl\.|drivebot\.sbs|r2\.dev|\.(?:mkv|mp4|m3u8)(?:[?#]|$))""")
    internal val QUALITY_TEXT_RE = Regex("""(?i)\b(2160p|1440p|1080p|720p|480p|4k)\b""")
    internal val VIDEO_EXT = Regex("""(?i)\.(?:mkv|mp4|m3u8)(?:[?#]|$)""")
    internal val TAGGED_SEASON = Regex("""(?i)\bS\d{1,2}\b|\bSeason\s*\d""")
    internal val HUB_QUALITY = Regex("""\b(2160p|1440p|1080p|720p|480p|4k)\b""", RegexOption.IGNORE_CASE)
    internal val NON_CONTENT_PATH = Regex("""/(category|tag|author|page|feed|search)/""", RegexOption.IGNORE_CASE)
    internal val NON_CONTENT_PATH_BASIC = Regex("""/(category|tag|author|page|search)/""", RegexOption.IGNORE_CASE)
    internal val HEADING_TAG = Regex("""h[1-6]""")
    internal val OG_TITLE = Regex("""<meta\s+property="og:title"\s+content="([^"]+)"""", RegexOption.IGNORE_CASE)
    internal val HTML_TITLE = Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE)
    internal val HUB_GATEWAY_HOST_ALT = Regex("""greenmotors|hubcdn|hubdrive|hubcloud""", RegexOption.IGNORE_CASE)
    internal val SIZE_TOKEN = Regex("""\d+(?:\.\d+)?\s?(?:GB|MB)""", RegexOption.IGNORE_CASE)
    internal const val MAX_FILE_LINKS = 15
}
