package com.mkvbase

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

internal data class ResolvedFile(
    val url: String,
    val browserOnly: Boolean,
)

internal fun b64DecodeText(input: String): String? {
    val clean = input.filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
    if (clean.length < 4 || clean.length % 4 == 1) return null
    val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val out = ArrayList<Byte>(padded.length * 3 / 4)
    var i = 0
    while (i < padded.length) {
        val chunk = padded.substring(i, i + 4)
        val values = chunk.map { c ->
            when (c) {
                '=' -> 0
                else -> alphabet.indexOf(c).takeIf { it >= 0 } ?: return null
            }
        }
        val triple = (values[0] shl 18) or (values[1] shl 12) or (values[2] shl 6) or values[3]
        out.add(((triple shr 16) and 0xFF).toByte())
        if (chunk[2] != '=') out.add(((triple shr 8) and 0xFF).toByte())
        if (chunk[3] != '=') out.add((triple and 0xFF).toByte())
        i += 4
    }
    return runCatching { String(out.toByteArray(), Charsets.UTF_8) }.getOrNull()
}

/** Turns a vault file-host link into playable direct file links. */
internal object FileHostResolver {

    private val ORIGIN = Regex("""^https?://[^/]+""")
    private val ARCHIVE_URL = Regex("""\.(?:zip|rar|7z|tar|gz)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
    private val PIXELDRAIN_PAGE =
        Regex("""(?i)(https?://pixeldrain\.[a-z.]+)/(?:api/file|u)/([A-Za-z0-9_\-]+)""")
    private val PIXELDRAIN_SHORT = Regex("""pixeldrain\.[a-z]+/u/([a-zA-Z0-9]+)""")
    private val GOOGLE_VIDEO =
        Regex("""(https?://video-downloads\.googleusercontent\.com/[^"'\s<>]+)""")
    private val TOKEN_URL_ABS = Regex("""https?://[^"' ]*?(?:hubcloud|hubdrive)\.php\?[^"' ]+""")
    private val TOKEN_URL_REL = Regex("""(?:hubcloud|hubdrive)\.php\?[^"' ]+""")
    private val REURL_VAR = Regex("""var\s+reurl\s*=\s*"([^"]+)"""")
    private val HUB_DRIVE_NEXT = Regex("""https?://hubcloud\.[a-z.]+/drive/[A-Za-z0-9]+""")
    private val BTN_CLASS = Regex("""\bbtn\b""")
    private val VIDEO_EXT = Regex("""(?i)\.(?:mkv|mp4|m3u8|webm)(?:[?#]|$)""")

    suspend fun resolve(
        url: String,
        referer: String,
        headers: Map<String, String>,
    ): List<ResolvedFile> {
        pixeldrainDirect(url)?.let { return listOf(ResolvedFile(it, browserOnly = false)) }
        if (GOOGLE_VIDEO.containsMatchIn(url)) {
            return listOf(ResolvedFile(url, browserOnly = false))
        }
        if (url.contains("hubcloud.", true) || url.contains("hubdrive.", true) ||
            url.contains("hubcdn.", true)
        ) {
            val files = hubDriveFiles(url, referer, headers, depth = 0)
            if (files.isNotEmpty()) {
                return files.distinct().map { ResolvedFile(it, browserOnly = false) }
            }
            return listOf(ResolvedFile(url, browserOnly = true))
        }
        if (url.contains("gdflix", true)) {
            val files = gdflixMirrors(url, referer, headers)
            if (files.isNotEmpty()) {
                return files.distinct().map { ResolvedFile(it, browserOnly = false) }
            }
            return listOf(ResolvedFile(url, browserOnly = true))
        }
        if (VIDEO_EXT.containsMatchIn(url) || url.contains("instadl", true) ||
            url.contains("busycdn", true)
        ) {
            return listOf(ResolvedFile(url, browserOnly = false))
        }
        return listOf(ResolvedFile(url, browserOnly = true))
    }

    internal fun pixeldrainDirect(url: String): String? {
        val m = PIXELDRAIN_PAGE.find(url) ?: return null
        return "${m.groupValues[1]}/api/file/${m.groupValues[2]}"
    }

    private suspend fun fetchPage(
        url: String,
        referer: String,
        headers: Map<String, String>,
        timeoutSec: Long = 10,
    ): Pair<String, String>? = withTimeoutOrNull(timeoutSec * 1000L + 2000L) {
        runCatching {
            val res = app.get(
                url,
                timeout = timeoutSec,
                headers = headers + mapOf("Referer" to referer),
            )
            res.text.takeIf { it.isNotBlank() }?.let { it to res.url }
        }.getOrNull()
    }

    private suspend fun hubDriveFiles(
        driveUrl: String,
        referer: String,
        headers: Map<String, String>,
        depth: Int,
    ): List<String> {
        if (depth > 3) return emptyList()
        if (driveUrl.contains("hubdrive.", true) || driveUrl.contains("hubcdn.", true)) {
            val index = fetchPage(driveUrl, referer, headers)?.first ?: return emptyList()
            val reurl = REURL_VAR.find(index)?.groupValues?.get(1)
            val direct = reurl?.substringAfter("r=", "")
                ?.replace('-', '+')?.replace('_', '/')
                ?.let { b64DecodeText(it) }
                ?.substringAfter("link=", "")
                ?.takeIf { it.startsWith("http") }
            if (direct != null) return listOf(direct)
            val next = HUB_DRIVE_NEXT.find(index)?.value ?: return emptyList()
            return hubDriveFiles(next, driveUrl, headers, depth + 1)
        }

        val page = fetchPage(driveUrl, referer, headers, timeoutSec = 8) ?: return emptyList()
        val (drive, finalUrl) = page
        googleVideoLink(drive, finalUrl)?.let { return listOf(it) }
        val tokenUrl = TOKEN_URL_ABS.find(drive)?.value
            ?: TOKEN_URL_REL.find(drive)?.value?.let { rel ->
                val origin = ORIGIN.find(driveUrl)?.value ?: return emptyList()
                "$origin/$rel"
            } ?: return emptyList()
        val tokenPage = fetchPage(tokenUrl, driveUrl, headers)?.first ?: return emptyList()
        return hubFileButtons(tokenPage).mapNotNull { u ->
            if (u.contains("pixel.", true) || u.contains("workers.dev", true) ||
                u.contains("dl.php?link=", true)
            ) {
                pixelChainDirect(u, headers)
            } else {
                u
            }
        }
    }

    internal fun hubFileButtons(html: String): List<String> {
        val doc = Jsoup.parse(html)
        val out = ArrayList<String>()
        for (a in doc.select("a[href]")) {
            if (!BTN_CLASS.containsMatchIn(a.className())) continue
            var url = a.attr("href").trim()
            if (!url.startsWith("http") || ARCHIVE_URL.containsMatchIn(url)) continue
            if (url.contains("facebook.") || url.contains("twitter.") || url.contains("t.me") ||
                url.contains("/tg/") || url.contains("/admin")
            ) continue
            url = PIXELDRAIN_SHORT.find(url)?.let {
                url.replace("/u/${it.groupValues[1]}", "/api/file/${it.groupValues[1]}")
            } ?: url
            out.add(url)
        }
        return out.distinct()
    }

    private suspend fun pixelChainDirect(
        url: String,
        headers: Map<String, String>,
    ): String? {
        val finalUrl = withTimeoutOrNull(10_000L) {
            runCatching {
                app.get(url, timeout = 10, headers = headers).url
            }.getOrNull()
        } ?: return null
        if (finalUrl.contains("pixel.", true) || finalUrl.contains("workers.dev", true) ||
            finalUrl.contains("dl.php", true)
        ) {
            val m = Regex("""[?&]link=([^\s"]+)""").find(finalUrl) ?: return googleVideoLink("", finalUrl)
            val raw = m.groupValues[1].trim()
            val decoded = if (raw.contains('%')) {
                runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull()
            } else {
                raw
            }
            return decoded?.trim()?.takeIf { it.startsWith("http") }
                ?: googleVideoLink("", finalUrl)
        }
        return finalUrl.takeIf { it.startsWith("http") }
    }

    internal fun googleVideoLink(html: String, finalUrl: String): String? {
        val raw = GOOGLE_VIDEO.find(html)?.groupValues?.get(1)
            ?: finalUrl.substringAfter("dl.php?link=", "")
                .takeIf { it.startsWith("http") }
            ?: return null
        return runCatching {
            java.net.URLDecoder.decode(raw.replace("&amp;", "&"), "UTF-8")
        }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    private suspend fun gdflixMirrors(
        url: String,
        referer: String,
        headers: Map<String, String>,
    ): List<String> {
        val page = fetchPage(url, referer, headers, timeoutSec = 12) ?: return emptyList()
        val (html, finalUrl) = page
        googleVideoLink(html, finalUrl)?.let { return listOf(it) }
        val doc = Jsoup.parse(html, finalUrl)
        val out = ArrayList<String>()
        for (a in doc.select("a[href]")) {
            var href = a.attr("abs:href").trim()
            if (!href.startsWith("http") || ARCHIVE_URL.containsMatchIn(href)) continue
            if (href.contains("/login") || href.contains("t.me") || href.contains("/tg/")) continue
            val mirrorHost = listOf("instadl", "busycdn", "pixeldrain", "workers.dev")
                .any { href.contains(it, true) }
            if (!mirrorHost && !VIDEO_EXT.containsMatchIn(href)) continue
            pixeldrainDirect(href)?.let { href = it }
            out.add(href)
        }
        GOOGLE_VIDEO.find(html)?.value?.let { out.add(it) }
        return out.distinct()
    }
}
