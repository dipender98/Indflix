package com.indstream.providers.play4u

import com.indstream.Config
import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import kotlinx.coroutines.withTimeoutOrNull
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import java.nio.charset.Charsets

object Play4uResolver : ProviderResolver {

    override val id = "play4u"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "play4u page"
    override val missMessage = "play4u site changed: streams now require client-side decryption (no sealed URLs in HTML)"

    private const val ORIGIN = "https://play4u.org"
    private const val SEAL_KEY = "pa4u-stream-seal-v1"
    private const val SEAL_PREFIX = "pa!~"

    private val STREAM_URL_RE = Regex(""""m3u8_url"\s*:\s*"([^"]+)"""")
    private val K_DATA_RE = Regex(""""k"\s*:\s*(\{.*?\})""", RegexOption.DOT_MATCHES_ALL)

    internal fun paDecode(value: String?): String? {
        val s = value?.trim().orEmpty()
        if (s.isBlank()) return null
        if (!s.startsWith(SEAL_PREFIX)) return s.takeIf { it.startsWith("http") }
        val raw = base64UrlDecode(s.substring(SEAL_PREFIX.length)) ?: return null
        val key = SEAL_KEY.toByteArray(Charsets.UTF_8)
        val plain = ByteArray(raw.size)
        for (i in raw.indices) plain[i] = (raw[i].toInt() xor key[i % key.size].toInt()).toByte()
        return catching { String(plain, Charsets.UTF_8) }.getOrNull()
            ?.takeIf { it.startsWith("http") }
    }

    internal fun play4uStreamUrls(html: String?): List<String> {
        if (html.isNullOrBlank()) return emptyList()
        return STREAM_URL_RE.findAll(html)
            .mapNotNull { paDecode(it.groupValues[1]) }
            .distinct()
            .toList()
    }

    private fun extractKData(html: String): String? {
        return K_DATA_RE.find(html)?.groupValues?.get(1)
    }

    private fun paDecodeFromKData(kJson: String?): List<String> {
        val urls = mutableListOf<String>()
        kJson?.let { json ->
            try {
                val obj = org.json.JSONObject(json)
                val b64 = obj.optString("b", "")
                if (b64.isNotBlank()) {
                    val raw = base64UrlDecode(b64)
                    if (raw != null) {
                        // Try with SEAL_KEY
                        val key = SEAL_KEY.toByteArray(Charsets.UTF_8)
                        val plain = ByteArray(raw.size)
                        for (i in raw.indices) plain[i] = (raw[i].toInt() xor key[i % key.size].toInt()).toByte()
                        val decoded = String(plain, Charsets.UTF_8)
                        // Try to extract URLs from decoded data
                        val urlMatches = Regex("https?://[^\\s\"'<>]+\\.m3u8[^\\s\"'<>]*").findAll(decoded)
                        urls.addAll(urlMatches.map { it.value }.distinct())
                    }
                }
            } catch (e: Exception) {
                // Ignore parsing errors
            }
        }
        return urls
    }

    private fun base64UrlDecode(text: String): ByteArray? {
        val clean = text.trim().trimEnd('=')
        val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
        var acc = 0
        var nbits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '-' -> 62
                '_' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            nbits += 6
            if (nbits >= 8) {
                nbits -= 8
                out += ((acc shr nbits) and 0xFF).toByte()
            }
        }
        return out.toByteArray()
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val imdbId = ctx.id.takeIf { it.startsWith("tt") } ?: ctx.imdbId?.takeIf { it.startsWith("tt") }
        if (imdbId.isNullOrBlank()) {
            Log.w("IndStream", "${spec.id}: no imdb id")
            return emptyList()
        }
        val page = if (ctx.type == "movie") "$ORIGIN/watch/$imdbId"
        else "$ORIGIN/series/$imdbId/s-${ctx.season.toString().padStart(2, '0')}/ep-${ctx.episode.toString().padStart(2, '0')}"
        val html = withTimeoutOrNull(12_000L) {
            catching { fetchText(page, "$ORIGIN/", timeoutSec = 12) }.getOrNull()
        } ?: run { Log.w("IndStream", "${spec.id}: watch page no response"); return emptyList() }

        // Try legacy sealed URLs first
        var urls = play4uStreamUrls(html)

        // If no legacy URLs, try extracting from k.b data (new site format)
        if (urls.isEmpty()) {
            val kData = extractKData(html)
            urls = paDecodeFromKData(kData)
        }

        if (urls.isEmpty()) {
            Log.w("IndStream", "${spec.id}: no stream urls on watch page (site may have changed - streams now require client-side decryption)")
            return emptyList()
        }

        val out = ArrayList<RawStream>()
        for (url in urls) {
            val masterText = withTimeoutOrNull(8_000L) {
                catching { fetchText(url, page, timeoutSec = 8) }.getOrNull()
            } ?: continue
            if (!masterText.trimStart().startsWith("#EXTM3U")) continue
            val master = ManifestKit.parseMaster(masterText, url)
            val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
            if (height in 1 until Config.MIN_HEIGHT) continue
            out += RawStream(
                serverId = spec.id, serverName = spec.name,
                url = url, isM3u8 = true,
                referer = page,
                qualityHint = height,
                audioLabel = master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty(),
                inlineManifest = masterText,
                extraHeaders = mapOf(
                    "User-Agent" to HttpKit.userAgent,
                    "Referer" to page,
                ),
                subtitles = SubtitleKit.fromMaster(master, url),
            )
            break
        }
        if (out.isEmpty()) Log.w("IndStream", "${spec.id}: no playable master for ${ctx.type}/$imdbId")
        return out
    }
}
