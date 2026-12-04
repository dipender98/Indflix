package com.indstream.providers.vidrift

import com.indstream.Config

import android.util.Log
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.util.catching
import com.indstream.util.extractBalancedJson
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object VidriftResolver : ProviderResolver {

    override val id = "vidrift"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "vidrift embed"
    override val missMessage = "vidrift returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        if (type != "movie" && (season <= 0 || episode <= 0)) return emptyList()
        val base = "https://embed.vidrift.net"
        val page = if (type == "movie") "$base/embed/movie/$tmdbId"
        else "$base/embed/tv/$tmdbId/$season/$episode"

        val pageHeaders = mapOf("Accept" to "*/*", "User-Agent" to "")
        val html = withTimeoutOrNull(12_000L) {
            catching { app.get(page, timeout = 12, headers = pageHeaders).text }.getOrNull()
        } ?: run { Log.w("Vidrift", "embed no response"); return emptyList() }

        val mi = html.indexOf("var embedMeta")
        val brace = if (mi >= 0) html.indexOf('{', mi) else -1
        val json = if (brace >= 0) extractBalancedJson(html, brace) else null
        val meta = json?.let { catching { org.json.JSONObject(it) }.getOrNull() }

        val token = meta?.optString("playbackToken").orEmpty()
        val parent = meta?.optString("parent").orEmpty()
        val out = ArrayList<RawStream>()

        fun add(uRaw: String, name: String, maxH: Int) {
            if (maxH > 0 && maxH < Config.MIN_HEIGHT) return
            val u = uRaw.trim()
            if (u.isBlank()) return
            if (!u.contains(".m3u8", true) && !u.contains(".mp4", true)) return
            val abs = if (u.startsWith("http", true)) u else base + u
            val label = vidriftLabel(name).ifBlank { LinkNaming.languageLabel(name) }
            out += RawStream(
                serverId = spec.id, serverName = spec.name,
                url = abs, isM3u8 = abs.contains(".m3u8", true),
                referer = "$base/", qualityHint = maxH, audioLabel = label,
                extraHeaders = mapOf("Referer" to "$base/"),
            )
        }

        if (token.isNotBlank()) {
            val sourcePath = if (type == "movie") "movie/$tmdbId" else "tv/$tmdbId/$season/$episode"
            val apiHeaders = mapOf("Accept" to "application/json", "User-Agent" to "")
            val providers = listOf("titan", "atlas", "lyra", "orion")

            val perProvider = coroutineScope {
                providers.map { provider ->
                    async {
                        val url = "$base/api/source/$sourcePath?token=${java.net.URLEncoder.encode(token, "UTF-8")}" +
                            "&provider=$provider&parent=${java.net.URLEncoder.encode(parent, "UTF-8")}"
                        val resp = withTimeoutOrNull(12_000L) {
                            catching { app.get(url, timeout = 12, headers = apiHeaders).text }.getOrNull()
                        }
                        val jo = resp?.let { catching { org.json.JSONObject(it) }.getOrNull() }
                        val streamsArr = jo?.optJSONArray("streams") ?: return@async emptyList<Triple<String, String, Int>>()
                        (0 until streamsArr.length()).mapNotNull { i ->
                            val o = streamsArr.optJSONObject(i) ?: return@mapNotNull null
                            val u = o.optString("url").ifBlank { o.optString("proxyUrl") }
                            val rungs = o.optJSONArray("rungs")
                            var maxH = 0
                            if (rungs != null) for (j in 0 until rungs.length()) {
                                val r = rungs.optJSONObject(j) ?: continue
                                maxH = maxOf(maxH, r.optInt("height"))
                            }
                            Triple(u, o.optString("name"), maxH)
                        }
                    }
                }.awaitAll()
            }
            for (triples in perProvider) {
                if (out.isNotEmpty()) break
                triples.forEach { (u, name, maxH) -> add(u, name, maxH) }
            }
        }

        if (out.isNotEmpty()) {
            val external = out.filter { !it.url.contains(".vidrift.net", true) }
            if (external.isNotEmpty()) {
                out.clear()
                out.addAll(external)
            } else {
                out.removeAll { it.qualityHint <= 0 }
            }
        }

        if (out.isEmpty()) {
            for ((rel, label, height) in vidriftStreams(html)) {
                add(rel, label, height)
            }
        }

        if (out.isEmpty()) {
            val evion = meta?.optString("evionUrl").orEmpty()
            if (evion.isNotBlank() && evion.contains(".m3u8", true)) {
                add(evion, "", 0)
            }
        }

        Log.d("Vidrift", "parsed ${out.size} streams for $type/$tmdbId")
        return out
    }

    internal fun vidriftStreams(html: String): List<Triple<String, String, Int>> {
        val mi = html.indexOf("var embedMeta")
        val brace = if (mi >= 0) html.indexOf('{', mi) else -1
        val json = if (brace >= 0) extractBalancedJson(html, brace) else null
        val meta = json?.let { catching { org.json.JSONObject(it) }.getOrNull() } ?: return emptyList()
        val out = ArrayList<Triple<String, String, Int>>()
        meta.optJSONArray("orionStreams")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url").takeIf { it.isNotBlank() } ?: continue
                if (!u.contains(".m3u8", true) && !u.contains(".mp4", true)) continue
                val rungs = o.optJSONArray("rungs")
                var maxH = 0
                if (rungs != null) for (j in 0 until rungs.length()) {
                    val r = rungs.optJSONObject(j) ?: continue
                    maxH = maxOf(maxH, r.optInt("height"))
                }
                out += Triple(u, vidriftLabel(o.optString("name")), maxH)
            }
        }
        if (out.isEmpty()) {
            meta.optString("evionUrl").takeIf { it.isNotBlank() && it.contains(".m3u8", true) }?.let { out += Triple(it, "", 0) }
        }
        return out
    }

    private fun vidriftLabel(name: String): String {
        val tok = name.split(Regex("[^A-Za-z]+")).lastOrNull { it.isNotBlank() } ?: return ""
        return when (tok.lowercase()) {
            "hindi", "tamil", "telugu", "english", "kannada", "malayalam", "bengali", "marathi", "punjabi", "original" ->
                tok.replaceFirstChar { it.uppercase() }
            else -> ""
        }
    }
}
