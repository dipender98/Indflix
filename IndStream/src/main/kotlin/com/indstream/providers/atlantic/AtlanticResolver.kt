package com.indstream.providers.atlantic

import com.indstream.Config

import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.heightHintOf
import com.indstream.util.withJsonSubtitles

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object AtlanticResolver : ProviderResolver {

    override val id = "atlantic"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "atlantic api"
    override val missMessage = "atlantic returned no streams (soft miss, no breaker trip)"

    private const val ATLANTIC_REFERER = "https://atlantic.bz/"

    private val BROWSER_HEADERS = mapOf(
        "User-Agent" to HttpKit.userAgent,
        "Origin" to "https://atlantic.bz",
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "cross-site",
    )

    internal data class AtlanticTrack(
        val url: String,
        val quality: String,
        val language: String,
        val codec: String,
        val bytes: Long,
        val kind: String,
    )

    internal fun atlanticTracks(jsonText: String?): List<AtlanticTrack> {
        if (jsonText.isNullOrBlank()) return emptyList()
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val tracks = root.optJSONArray("tracks") ?: return emptyList()
        val out = ArrayList<AtlanticTrack>(tracks.length())
        for (i in 0 until tracks.length()) {
            val track = tracks.optJSONObject(i) ?: continue
            val url = track.optString("url").trim()
            if (!url.startsWith("http")) continue
            out += AtlanticTrack(
                url = url,
                quality = track.optString("quality"),
                language = track.optString("lang"),
                codec = track.optString("codec"),
                bytes = track.optLong("size", 0L),
                kind = track.optString("kind"),
            )
        }
        return out
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val jsonText = fetchText(
            ctx.embedUrl,
            referer = ATLANTIC_REFERER,
            timeoutSec = 12,
            headers = BROWSER_HEADERS,
        )
        val tracks = atlanticTracks(jsonText)
        if (tracks.isEmpty()) {
            Log.w("IndStream", "${spec.id}: no tracks for ${ctx.type}/${ctx.tmdbId}")
            return emptyList()
        }
        val out = LinkedHashMap<String, RawStream>()
        for (track in tracks) {
            if (out.containsKey(track.url)) continue
            val height = heightHintOf(track.quality)
            if (height in 1 until Config.MIN_HEIGHT) continue
            val audio = LinkNaming.languageLabel(track.language)
            val isHls = track.kind.equals("hls", true) || track.url.contains(".m3u8", true)
            val isDash = track.url.contains(".mpd", true)
            out[track.url] = RawStream(
                serverId = spec.id,
                serverName = spec.name,
                url = track.url,
                isM3u8 = isHls || isDash,
                isDash = isDash,
                // Signed track URLs reject any Referer header (HTTP 429 in the player).
                referer = null,
                qualityHint = height,
                audioPriority = when {
                    audio.startsWith("Hindi") -> 4
                    audio.isBlank() -> 0
                    else -> 1
                },
                audioLabel = audio,
                sizeLabel = sizeLabel(track.bytes),
                mediaLabel = codecLabel(track.codec),
            )
        }
        if (out.isEmpty()) return emptyList()
        Log.d("IndStream", "${spec.id}: ${out.size} streams for ${ctx.type}/${ctx.tmdbId}")
        val root = catching { org.json.JSONObject(jsonText.orEmpty()) }.getOrNull()
        return withJsonSubtitles(out.values.toList(), root, ATLANTIC_REFERER)
    }

    private fun codecLabel(codec: String): String = when (codec.lowercase()) {
        "hevc", "h265", "h.265" -> "HEVC"
        "h264", "avc", "h.264" -> "H.264"
        "av1" -> "AV1"
        else -> ""
    }

    private fun sizeLabel(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> java.lang.String.format(
            java.util.Locale.US, "%.1fGB", bytes / 1_000_000_000.0,
        )
        bytes >= 1_000_000L -> java.lang.String.format(
            java.util.Locale.US, "%.0fMB", bytes / 1_000_000.0,
        )
        else -> ""
    }
}
