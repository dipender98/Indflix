package com.indstream.providers.sevenmovies

import com.indstream.Config

import com.indstream.shared.CleanMissException
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerSpec
import com.indstream.util.GatewayKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import kotlinx.coroutines.delay

object SevenMoviesResolver : ProviderResolver {
    override val id = "7movies"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "api downloads"
    override val missMessage = "api downloads returned no files (soft miss, no breaker trip)"

    internal data class ApiDownloadRow(
        val file: String,
        val height: Int,
        val size: String,
        val languages: String,
        val token: String,
    )

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val url = if (type == "movie") ServerFarm.buildMovieUrl(spec, tmdbId.toString())
        else ServerFarm.buildTvUrl(spec, tmdbId.toString(), season, episode)
        val json = fetchText(url, spec.referer, timeoutSec = 10) ?: throw CleanMissException("no api answer")
        val rows = apiDownloadRows(json)
            .filter { it.height <= 0 || it.height >= Config.MIN_HEIGHT }
            .sortedByDescending { it.height }
            .take(GatewayKit.MAX_FILE_LINKS)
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
                if (found.startsWith("http")) direct = encodeUrlPath(found)
                else if (attempt == 0) delay(250)
            }
            if (direct.isBlank()) continue
            val audio = LinkNaming.languageLabel(row.languages)
            out += RawStream(
                spec.id,
                listOf(spec.name, "${row.height}p").joinToString(" "),
                direct,
                direct.contains(".m3u8", ignoreCase = true),
                GatewayKit.ORIGIN.find(direct)?.value ?: spec.referer,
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

    /** Literal brackets/spaces in a file path make the URL unparseable; encode them (existing %XX stays). */
    private fun encodeUrlPath(url: String): String {
        val sb = StringBuilder(url.length + 16)
        for (ch in url) {
            when (ch) {
                ' ', '[', ']', '{', '}', '|', '\\', '^', '`', '"', '<', '>' ->
                    sb.append('%').append(java.lang.String.format(java.util.Locale.US, "%02X", ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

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
            val height = GatewayKit.releaseHeightOf(row.optString("quality"))
            if (height > 0 && height < Config.MIN_HEIGHT) continue
            val size = row.optString("size").trim()
            val langs = row.optJSONArray("languages")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.orEmpty().joinToString(", ")
            out += ApiDownloadRow(file, height, size, langs, token)
        }
        return out
    }
}
