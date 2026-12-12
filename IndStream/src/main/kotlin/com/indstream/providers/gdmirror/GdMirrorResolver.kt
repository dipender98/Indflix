package com.indstream.providers.gdmirror

import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.catching
import com.indstream.providers.modiplay.ModiplayKit
import com.indstream.util.fetchText
import com.indstream.util.gdMirrorAdMarker
import com.indstream.util.isImageSegment
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object GdMirrorResolver : ProviderResolver {

    override val id = "gdmirror"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "gd mirror"
    override val missMessage = "gd mirror returned no streams (soft miss, no breaker trip)"

    private object GdMirrorVars {
        const val API = "https://streams.theneozen.com"
        const val PLAYER = "https://pro.theneozen.com"
        const val KEY = "e11a7debaaa4f5d25b671706ffe4d2acb56efbd4"
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        /** The embed network rotates its front domains; the page itself names the live api/player hosts. */
        val EMBED_HOSTS = listOf(API, "https://streams.iqsmartgames.com")
    }

    private data class GdMirrorEmbed(
        val pageUrl: String,
        val kind: String,
        val id: String,
        val season: String?,
        val episode: String?,
        val key: String?,
    )

    private data class GdMirrorSourceVars(
        val api: String,
        val player: String,
        val playerHost: String,
        val idType: String,
        val id: String,
        val season: String?,
        val epname: String?,
        val key: String,
    )

    private fun gdMirrorLooksAd(value: String?): Boolean =
        value?.trim()?.takeIf { it.isNotEmpty() }?.let { gdMirrorAdMarker.containsMatchIn(it) } == true

    private fun gdMirrorLooksManifest(value: String): Boolean {
        val clean = value.substringBefore('?').substringBefore('#').lowercase()
        if (clean.contains(".m3u8") || clean.contains(".mpd") || clean.endsWith(".txt")) return true
        return clean.contains("/m/") && !clean.substringAfterLast('/').contains('.')
    }

    private fun gdMirrorFirstPlaylistUri(manifest: String): String? =
        manifest.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }

    private fun gdMirrorFirstVideoUri(manifest: String): String? =
        manifest.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .firstOrNull { !isImageSegment(it) }

    private const val PROBE_TIMEOUT_MS = 6_000L

    private data class GdProbe(
        val url: String,
        val master: String,
        val height: Int,
        val ms: Long,
    )

    private data class GdCandidate(val url: String, val site: String)

    private suspend fun gdMirrorProbe(url: String, headers: Map<String, String>): GdProbe? {
        val started = System.currentTimeMillis()
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
        val master = fetchText(url, referer, 6, headers) ?: return null
        if (!master.contains("#EXTM3U", ignoreCase = true)) return null
        val first = gdMirrorFirstPlaylistUri(master) ?: return null
        var mediaUrl = gdMirrorAbsolute(url, first)
        if (gdMirrorLooksManifest(mediaUrl)) {
            val child = fetchText(mediaUrl, referer, 6, headers) ?: return null
            val segment = gdMirrorFirstVideoUri(child) ?: return null
            mediaUrl = gdMirrorAbsolute(mediaUrl, segment)
        }
        if (gdMirrorLooksAd(mediaUrl)) return null
        if (!gdMirrorSegmentOk(mediaUrl, headers)) return null
        val height = ManifestKit.bestHeightOf(master, url).takeIf { it > 0 } ?: 0
        return GdProbe(url, master, height, System.currentTimeMillis() - started)
    }

    private suspend fun gdMirrorSegmentOk(url: String, headers: Map<String, String>): Boolean {
        val probeHeaders = LinkedHashMap(headers).apply {
            put("Range", "bytes=0-1023")
            putIfAbsent("Accept-Encoding", "identity")
        }
        val result = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            catching {
                val response = app.get(url, timeout = 6, headers = probeHeaders)
                val type = response.headers["Content-Type"].orEmpty().lowercase()
                response.code in 200..299 &&
                    !type.startsWith("image/") &&
                    !type.contains("text/html") &&
                    !type.contains("json")
            }.getOrNull()
        }
        return result == true
    }

    private fun gdMirrorBase64(value: String): ByteArray? {
        runCatching { android.util.Base64.decode(value, android.util.Base64.DEFAULT) }
            .getOrNull()?.let { return it }
        return runCatching { java.util.Base64.getMimeDecoder().decode(value) }.getOrNull()
    }

    private data class GdMirrorFile(val slug: String, val fileName: String)

    private data class GdMirrorMirror(val site: String, val base: String, val url: String)

    private fun gdMirrorParseEmbed(url: String): GdMirrorEmbed? {
        val path = Regex("""/embed/(movie|tv)/([^/?#]+)(?:/(\d+)(?:/(\d+))?)?""").find(url) ?: return null
        val key = Regex("""[?&]key=([^&#]+)""").find(url)?.groupValues?.get(1)
        return GdMirrorEmbed(
            pageUrl = url,
            kind = path.groupValues[1],
            id = path.groupValues[2],
            season = path.groupValues[3].ifEmpty { null },
            episode = path.groupValues[4].ifEmpty { null },
            key = key?.ifEmpty { null },
        )
    }

    private fun gdMirrorJsVar(page: String, name: String): String? =
        Regex("""(?:let|var|const)\s+$name\s*=\s*["']([^"']*)["']""").find(page)?.groupValues?.get(1)

    private fun gdMirrorParseVars(page: String, embed: GdMirrorEmbed): GdMirrorSourceVars {
        val id = gdMirrorJsVar(page, "FinalID")?.ifEmpty { null } ?: embed.id
        val idType = gdMirrorJsVar(page, "idType")?.ifEmpty { null }
            ?: if (id.startsWith("tt")) "imdbid" else "tmdbid"
        val key = gdMirrorJsVar(page, "myKey")?.ifEmpty { null }
            ?: embed.key?.ifEmpty { null }
            ?: GdMirrorVars.KEY
        val api = gdMirrorJsVar(page, "api_url")?.trimEnd('/')?.ifEmpty { null } ?: GdMirrorVars.API
        val player = gdMirrorJsVar(page, "player_base")?.trimEnd('/')?.ifEmpty { null } ?: GdMirrorVars.PLAYER
        val season = gdMirrorJsVar(page, "season")?.ifEmpty { null } ?: embed.season
        val epname = gdMirrorJsVar(page, "epname")?.ifEmpty { null } ?: embed.episode
        val host = Regex("""^https?://[^/]+""").find(player)?.value?.substringAfter("://").orEmpty()
        return GdMirrorSourceVars(api, player, host, idType, id, season, epname, key)
    }

    private fun gdMirrorApiUrl(v: GdMirrorSourceVars): String {
        val enc: (String) -> String = { java.net.URLEncoder.encode(it, "UTF-8") }
        return if (v.season != null || v.epname != null) {
            "${v.api}/myseriesapi?${v.idType}=${enc(v.id)}&season=${enc(v.season.orEmpty())}" +
                "&epname=${enc(v.epname.orEmpty())}&key=${enc(v.key)}"
        } else {
            "${v.api}/mymovieapi?${v.idType}=${enc(v.id)}&key=${enc(v.key)}"
        }
    }

    private fun gdMirrorParseFiles(json: org.json.JSONObject): List<GdMirrorFile> {
        val arr = json.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<GdMirrorFile>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val slug = o.optString("fileslug").trim().takeIf { it.isNotEmpty() } ?: continue
            out += GdMirrorFile(slug, o.optString("filename"))
        }
        return out
    }

    private fun gdMirrorParseMirrors(body: String): List<GdMirrorMirror> {
        val root = runCatching { org.json.JSONObject(body) }.getOrNull() ?: return emptyList()
        val sources = root.optJSONObject("sources") ?: return emptyList()
        val decoded = gdMirrorBase64(root.optString("mresult")) ?: return emptyList()
        val mresult = runCatching { org.json.JSONObject(String(decoded, Charsets.UTF_8)) }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<GdMirrorMirror>()
        val keys = sources.keys()
        while (keys.hasNext()) {
            val siteKey = keys.next()
            val o = sources.optJSONObject(siteKey) ?: continue
            val code = mresult.optString(siteKey).takeIf { it.isNotBlank() } ?: continue
            val base = o.optString("siteUrl").takeIf { it.startsWith("http") } ?: continue
            val site = o.optString("friendlyName").ifBlank { siteKey }
            out += GdMirrorMirror(site, base, base + code)
        }
        return out.sortedWith(
            compareBy(
                { if (it.site.lowercase() == "streamhg") 0 else if (it.site.lowercase() == "earnvids") 1 else 2 },
                { it.site },
            ),
        )
    }

    private fun gdMirrorExtractHls(html: String, mirrorBase: String): List<String> {
        val start = html.indexOf("eval(function(p,a,c,k,e,d)")
        val end = if (start >= 0) html.indexOf(".split('|')))", start) else -1
        val unpacked = if (start >= 0 && end > start) {
            gdMirrorUnpack(html.substring(start, end + ".split('|')))".length))
        } else html
        val text = unpacked ?: html
        return listOf("hls4", "hls3", "hls2").mapNotNull { tag ->
            Regex(""""$tag"\s*:\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() }
                ?.let { gdMirrorAbsolute(mirrorBase, it.replace("\\/", "/")) }
        }.distinct()
    }

    private fun gdMirrorAbsolute(base: String, ref: String): String {
        if (ref.startsWith("http", ignoreCase = true)) return ref
        if (ref.startsWith("//")) return "https:$ref"
        return runCatching { java.net.URI(base).resolve(ref).toString() }.getOrNull()
            ?.takeIf { it.startsWith("http") } ?: ManifestKit.resolveUrl(base, ref)
    }

    private fun gdMirrorUnpack(block: String): String? = runCatching {
        val m = Regex("""\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*)'\.split\('\|'\)\)\)""")
            .find(block) ?: return null
        val p = gdMirrorUnescape(m.groupValues[1])
        val a = m.groupValues[2].toInt()
        val c = m.groupValues[3].toInt()
        val k = m.groupValues[4].split('|')
        fun keyOf(n: Int): String {
            var x = n
            var s = ""
            do {
                val d = x % a
                s = (if (d > 35) (d + 29).toChar().toString() else d.toString(a)) + s
                x /= a
            } while (x > 0)
            return s
        }
        var s = p
        for (i in c - 1 downTo 0) {
            val rep = k.getOrNull(i).orEmpty()
            if (rep.isEmpty()) continue
            s = Regex("\\b${Regex.escape(keyOf(i))}\\b").replace(s, java.util.regex.Matcher.quoteReplacement(rep))
        }
        s
    }.getOrNull()

    private fun gdMirrorUnescape(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch != '\\' || i + 1 >= s.length) {
                out.append(ch)
                i++
                continue
            }
            when (val e = s[i + 1]) {
                '\\' -> out.append('\\')
                '\'' -> out.append('\'')
                '"' -> out.append('"')
                '/' -> out.append('/')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'x' -> {
                    out.append(s.substring(i + 2, minOf(i + 4, s.length)).toIntOrNull(16)?.toChar() ?: e)
                    i += 2
                }
                'u' -> {
                    out.append(s.substring(i + 2, minOf(i + 6, s.length)).toIntOrNull(16)?.toChar() ?: e)
                    i += 4
                }
                else -> out.append(e)
            }
            i += 2
        }
        return out.toString()
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> = coroutineScope {
        // Two independent routes: the theneozen embed API and the modiplay download index, which
        // lists the same file hosts under their download URLs.
        val embedRoute = async { resolveEmbedNetwork(ctx) }
        val downloadRoute = async { resolveModiplay(ctx) }
        (embedRoute.await() + downloadRoute.await()).distinctBy { it.url.substringBefore('?') }
    }

    private suspend fun resolveModiplay(ctx: ResolveContext): List<RawStream> {
        if (ctx.type != "movie" && (ctx.season <= 0 || ctx.episode <= 0)) return emptyList()
        val (title, year) = ModiplayKit.titleYear(ctx.tmdbId, ctx.type) ?: return emptyList()
        return catching {
            val pages = ModiplayKit.downloadPages(title, year, ctx.type, ctx.season, ctx.episode)
            val links = ModiplayKit.collectFromPages(pages)
            if (links.isEmpty()) emptyList() else ModiplayKit.resolve(ctx.spec, links, title)
        }.getOrDefault(emptyList())
    }

    private suspend fun resolveEmbedNetwork(ctx: ResolveContext): List<RawStream> = coroutineScope {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val imdbId = ctx.imdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        if (type != "movie" && (season <= 0 || episode <= 0)) return@coroutineScope emptyList()
        val id = if (type == "movie" && !imdbId.isNullOrBlank()) imdbId else tmdbId.toString()
        val headers = mapOf("User-Agent" to GdMirrorVars.UA, "Accept" to "text/html,*/*")
        var pageUrl = ""
        var html: String? = null
        for (host in GdMirrorVars.EMBED_HOSTS) {
            val candidate = if (type == "movie") {
                "$host/embed/movie/$id?key=${GdMirrorVars.KEY}#"
            } else {
                "$host/embed/tv/$tmdbId/$season/$episode?key=${GdMirrorVars.KEY}#"
            }
            val page = fetchText(candidate, "$host/", 12, headers)
            if (!page.isNullOrBlank()) {
                pageUrl = candidate
                html = page
                break
            }
        }
        val page = html ?: return@coroutineScope emptyList()
        val embed = gdMirrorParseEmbed(pageUrl) ?: return@coroutineScope emptyList()
        val vars = gdMirrorParseVars(page, embed)
        val json = fetchText(
            gdMirrorApiUrl(vars),
            embed.pageUrl,
            12,
            mapOf("User-Agent" to GdMirrorVars.UA, "Accept" to "application/json, text/plain, */*"),
        ) ?: return@coroutineScope emptyList()
        val files = gdMirrorParseFiles(runCatching { org.json.JSONObject(json) }.getOrNull() ?: return@coroutineScope emptyList())
            .sortedByDescending { it.fileName.contains("hindi", ignoreCase = true) }
            .take(2)
        if (files.isEmpty()) return@coroutineScope emptyList()

        val sem = Semaphore(2)
        files.map { file ->
            async { sem.withPermit { gdMirrorResolveFile(spec, vars, file, headers) } }
        }.awaitAll().flatten()
    }

    internal suspend fun resolveFileHostSlug(
        spec: com.indstream.catalog.ServerSpec,
        slug: String,
        fileName: String = "",
    ): List<RawStream> {
        val player = GdMirrorVars.PLAYER
        val vars = GdMirrorSourceVars(
            api = GdMirrorVars.API,
            player = player,
            playerHost = player.substringAfter("://"),
            idType = "tmdbid",
            id = slug,
            season = null,
            epname = null,
            key = GdMirrorVars.KEY,
        )
        val headers = mapOf(
            "User-Agent" to GdMirrorVars.UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        return gdMirrorResolveFile(spec, vars, GdMirrorFile(slug, fileName), headers)
    }

    private suspend fun gdMirrorResolveFile(
        spec: com.indstream.catalog.ServerSpec,
        vars: GdMirrorSourceVars,
        file: GdMirrorFile,
        headers: Map<String, String>,
    ): List<RawStream> {
        val enc: (String) -> String = { java.net.URLEncoder.encode(it, "UTF-8") }
        val form = "sid=${enc(file.slug)}&UserFavSite=&currentDomain=${enc(vars.playerHost)}"
            .toRequestBody("application/x-www-form-urlencoded".toMediaType())
        val helper = withTimeoutOrNull(7_000L) {
            catching {
                app.post(
                    "${vars.player}/embedhelper2.php",
                    timeout = 7,
                    headers = headers + ("Referer" to "${vars.player}/"),
                    requestBody = form,
                ).text
            }.getOrNull()
        } ?: return emptyList()
        val hindi = file.fileName.contains("hindi", ignoreCase = true)
        val playbackHeaders = headers + mapOf(
            "Referer" to "${vars.player}/",
            "Origin" to vars.player,
        )
        val mirrors = gdMirrorParseMirrors(helper).take(3)
        val pages = coroutineScope {
            mirrors.map { mirror ->
                async { mirror to fetchText(mirror.url, "${vars.player}/", 6, headers) }
            }.awaitAll()
        }
        val candidates = ArrayList<GdCandidate>()
        for ((mirror, html) in pages) {
            if (html.isNullOrBlank()) continue
            for (url in gdMirrorExtractHls(html, mirror.base).take(2)) {
                candidates += GdCandidate(url, mirror.site)
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val sem = Semaphore(6)
        val probes = coroutineScope {
            candidates.distinctBy { it.url }.map { candidate ->
                async {
                    sem.withPermit {
                        gdMirrorProbe(candidate.url, playbackHeaders)?.let { candidate to it }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        return probes.sortedBy { it.second.ms }.take(2).map { (candidate, probe) ->
            RawStream(
                serverId = spec.id,
                serverName = "${spec.name} (${candidate.site})",
                url = probe.url,
                isM3u8 = true,
                referer = "${vars.player}/",
                audioLabel = if (hindi) "Hindi" else "",
                qualityHint = probe.height,
                inlineManifest = probe.master,
                extraHeaders = playbackHeaders,
                verified = true,
                probeMs = probe.ms,
                strictLiveness = true,
                refreshesCache = true,
            )
        }
    }
}
