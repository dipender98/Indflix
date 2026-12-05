package com.indstream.providers.vidly

import com.indstream.Config

import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.okHeaders
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object VidlyResolver : ProviderResolver {

    override val id = "vidly"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "vidly embed"
    override val missMessage = "vidly returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val origin = "https://vidly.pro"
        return try {
            val page = if (type == "movie") ServerFarm.buildMovieUrl(spec, tmdbId.toString())
            else ServerFarm.buildTvUrl(spec, tmdbId.toString(), season, episode)
            val html = withTimeoutOrNull(12_000L) {
                catching { app.get(page, timeout = 12, headers = okHeaders("$origin/")).text }.getOrNull()
            } ?: run { Log.w("Vidly", "embed no response"); return emptyList() }
            val urls = vidlyStreams(html)
            if (urls.isEmpty()) {
                Log.w("Vidly", "no stream in embed for $type/$tmdbId")
                return emptyList()
            }
            val out = ArrayList<RawStream>(urls.size)
            for (url in urls.take(4)) {
                val masterText = catching { fetchText(url, "$origin/", timeoutSec = 6) }.getOrNull()
                val master = ManifestKit.parseMaster(masterText, url)
                val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
                if (height in 1 until Config.MIN_HEIGHT) continue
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
            Log.d("Vidly", "parsed ${out.size} streams for $type/$tmdbId")
            out
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("Vidly", "resolve failed: ${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }
    }

    private val VIDLY_M3U8 = Regex("""https?://[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)

    internal fun vidlyStreams(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val text = html.replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003f", "?")
        return VIDLY_M3U8.findAll(text)
            .map { it.value.trim() }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()
    }
}
