package com.indstream.resolvers

import android.util.Log
import com.indstream.HttpKit
import com.indstream.ManifestKit
import com.indstream.RawStream
import com.indstream.SubtitleKit
import com.indstream.kit.catching
import com.indstream.kit.fetchText
import com.indstream.kit.okHeaders
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull

object BingrResolver : ProviderResolver {

    override val id = "bingr"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "bingr cascade"
    override val missMessage = "bingr returned no streams (soft miss, no breaker trip)"

    internal val BINGR_SRVS = listOf("s40", "s70", "s80", "s81", "s62", "s63", "s30", "s60", "s61", "s31", "s3")

    internal data class BingrSource(val url: String, val quality: String, val label: String, val language: String)

    internal fun bingrBody(
        srv: String, type: String, id: String, title: String, year: String, season: Int, episode: Int,
    ): Map<String, Any?> {
        val query = LinkedHashMap<String, Any?>()
        query["title"] = title
        query["year"] = year
        if (type == "tv") { query["season"] = season; query["episode"] = episode }
        return mapOf("srv" to srv, "t" to (if (type == "tv") "tv" else "movie"), "id" to id, "query" to query)
    }

    internal fun bingrSources(jsonText: String): List<BingrSource> {
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<BingrSource>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.startsWith("http") } ?: continue
            out += BingrSource(
                url = url,
                quality = o.optString("quality", ""),
                label = o.optString("label", ""),
                language = o.optString("language", ""),
            )
        }
        return out
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val origin = "https://bingr.one"
        val page = if (type == "tv") "$origin/watch/tv/$tmdbId/$season/$episode"
        else "$origin/watch/movie/$tmdbId"
        val html = withTimeoutOrNull(12_000L) {
            catching { app.get(page, timeout = 12, headers = okHeaders("$origin/")).text }.getOrNull()
        } ?: run { Log.w("Bingr", "watch page no response"); return emptyList() }
        val urls = bingrStreams(html)
        if (urls.isEmpty()) {
            Log.w("Bingr", "no stream in watch page for $type/$tmdbId")
            return emptyList()
        }
        val out = ArrayList<RawStream>(urls.size)
        for (url in urls.take(3)) {
            val masterText = fetchText(url, "$origin/", timeoutSec = 6)
            val master = ManifestKit.parseMaster(masterText, url)
            val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
            if (height in 1..719) continue
            out += RawStream(
                serverId = spec.id, serverName = spec.name,
                url = url,
                isM3u8 = true,
                referer = "$origin/",
                qualityHint = height,
                audioLabel = master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty(),
                inlineManifest = masterText?.takeIf { master != null },
                extraHeaders = mapOf("User-Agent" to HttpKit.userAgent, "Referer" to "$origin/"),
                subtitles = master?.let { SubtitleKit.fromMaster(it, url) }.orEmpty(),
            )
        }
        Log.d("Bingr", "parsed ${out.size} streams for $type/$tmdbId")
        return out
    }

    private val BINGR_WATCH_M3U8 = Regex("""https?://[^"'\\s<>\\\\]+master\\.m3u8[^"'\\s<>\\\\]*""", RegexOption.IGNORE_CASE)

    internal fun bingrStreams(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val text = html.replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003f", "?")
            .replace("&amp;", "&")
            .replace("\\", "")
        return BINGR_WATCH_M3U8.findAll(text)
            .map { it.value.trim().trimEnd('\\') }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()
    }
}
