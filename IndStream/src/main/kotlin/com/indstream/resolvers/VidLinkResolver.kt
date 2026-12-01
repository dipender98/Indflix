package com.indstream.resolvers

import android.util.Log
import com.indstream.CleanMissException
import com.indstream.CryptoKit
import com.indstream.HttpKit
import com.indstream.LinkNaming
import com.indstream.ManifestKit
import com.indstream.RawStream
import com.indstream.ServerFarm
import com.indstream.kit.base64Url
import com.indstream.kit.catching
import com.indstream.kit.hexToBytes
import com.indstream.kit.namesOf
import com.indstream.kit.safeSnippet
import com.indstream.kit.withJsonSubtitles
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull

object VidLinkResolver : ProviderResolver {

    override val id = "vidlink"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "vidlink api"
    override val missMessage = "vidlink returned no streams (soft miss, no breaker trip)"

    private const val VIDLINK_KEY_HEX =
        "c75136c5668bbfe65a7ecad431a745db68b5f381555b38d8f6c699449cf11fcd"
    private val VIDLINK_NONCE = ByteArray(24)
    private const val VIDLINK_TIME_OFFSET_S = 480L
    internal val VIDLINK_TOKEN_OFFSETS = listOf(VIDLINK_TIME_OFFSET_S, 0L, 960L)
    internal val VIDLINK_PLAYER_HEADERS = mapOf("User-Agent" to "ExoPlayer")

    internal fun vidlinkPlaybackHeaders(quality: org.json.JSONObject): Map<String, String> {
        val h = quality.optJSONObject("headers")
        val referer = h?.optString("referer")?.takeIf { it.isNotBlank() }
        val origin = h?.optString("origin")?.takeIf { it.isNotBlank() }
        val out = LinkedHashMap<String, String>()
        if (referer == null && origin == null) {
            // One CDN rejects browser UAs and any Referer header.
            out["User-Agent"] = "ExoPlayer"
        } else {
            // Another CDN requires a browser UA plus the API-provided origin/referer.
            out["User-Agent"] = HttpKit.userAgent
            referer?.let { out["Referer"] = it }
            origin?.let { out["Origin"] = it }
        }
        return out
    }

    internal fun vidlinkToken(mediaId: String, timestampSeconds: Long): String {
        val key = hexToBytes(VIDLINK_KEY_HEX)
        val idBytes = mediaId.toByteArray(Charsets.UTF_8)
        val message = ByteArray(idBytes.size + 8)
        idBytes.copyInto(message, 0)
        for (i in 0 until 8) {
            message[idBytes.size + 7 - i] = ((timestampSeconds ushr (i * 8)) and 0xFF).toByte()
        }
        val box = CryptoKit.secretbox(message, VIDLINK_NONCE, key)
        val payload = ByteArray(24 + box.size)
        VIDLINK_NONCE.copyInto(payload, 0)
        box.copyInto(payload, 24)
        return base64Url(payload)
    }

    internal fun vidlinkTokenWithOffset(mediaId: String, offsetSec: Long): String =
        vidlinkToken(mediaId, System.currentTimeMillis() / 1000L + offsetSec)

    internal fun vidlinkMovieApiUrlAt(tmdbId: String, offsetSec: Long): String =
        ServerFarm.buildMovieUrl(
            ServerFarm.allServers.first { it.id == "vidlink" },
            vidlinkTokenWithOffset(tmdbId, offsetSec),
        )

    internal fun vidlinkTvApiUrlAt(tmdbId: String, season: Int, episode: Int, offsetSec: Long): String =
        ServerFarm.buildTvUrl(
            ServerFarm.allServers.first { it.id == "vidlink" },
            vidlinkTokenWithOffset(tmdbId, offsetSec),
            season,
            episode,
        )

    private fun vidlinkHeaders(mediaPageUrl: String): Map<String, String> = mapOf(
        "User-Agent" to HttpKit.userAgent,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to "https://vidlink.pro",
        "Referer" to mediaPageUrl,
    )

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val id = ctx.id
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val mediaPage = if (type == "movie") "https://vidlink.pro/movie/$id"
        else "https://vidlink.pro/tv/$id/$season/$episode"
        Log.d("VidLink", "mediaPage=$mediaPage")

        var root: org.json.JSONObject? = null
        for ((attempt, offset) in VIDLINK_TOKEN_OFFSETS.withIndex()) {
            val apiUrl = if (type == "movie") vidlinkMovieApiUrlAt(id, offset)
            else vidlinkTvApiUrlAt(id, season, episode, offset)
            val jsonText = withTimeoutOrNull(6_000L) {
                catching {
                    app.get(apiUrl, timeout = 6, headers = vidlinkHeaders(mediaPage)).text
                }.getOrNull()
            }
            if (jsonText.isNullOrBlank()) {
                Log.w("VidLink", "no API response (timeout/HTTP error) for $mediaPage")
                continue
            }
            if (jsonText.trim() == "null") {
                throw CleanMissException("vidlink: api returned null body (no multiLang source) for $mediaPage")
            }
            Log.d("VidLink", "attempt ${attempt + 1} offset +${offset}s: ${jsonText.length}B preview=${safeSnippet(jsonText)}")
            val parsed = catching { org.json.JSONObject(jsonText) }.getOrElse {
                Log.w("VidLink", "non-JSON response for $mediaPage (${jsonText.length}B, starts: ${safeSnippet(jsonText)})")
                continue
            }
            if (!parsed.has("error") && !parsed.has("code")) {
                root = parsed
                break
            }
            val err = parsed.optJSONObject("error") ?: parsed
            val code = err.optInt("code", -1)
            val msg = err.optString("message").ifBlank { err.optString("error") }.ifBlank { "unknown" }
            if (code == 2004 && attempt < VIDLINK_TOKEN_OFFSETS.lastIndex) {
                Log.w("VidLink", "2004 at offset +${offset}s â€” retrying with next offset")
                continue
            }
            if (code == 2004) {
                Log.e("VidLink", "CRITICAL: code 2004 â€” encryption key rotated! Update VIDLINK_KEY_HEX immediately. " +
                    "Extract the new key from https://vidlink.pro player JS bundles (look for 64-char hex near secretbox/sodium). " +
                    "Current key: ${VIDLINK_KEY_HEX.take(8)}...${VIDLINK_KEY_HEX.takeLast(8)}")
            } else {
                Log.w("VidLink", "API error code=$code msg=$msg")
            }
            return emptyList()
        }
        val resolved = root ?: return emptyList()

        val stream = resolved.optJSONObject("stream") ?: run {
            Log.w("VidLink", "no \"stream\" object; root keys=${namesOf(resolved)}")
            return emptyList()
        }

        val qualities = stream.optJSONObject("qualities")
        if (qualities != null && qualities.length() > 0) {
            val entries = qualities.names()?.let { n ->
                (0 until n.length()).mapNotNull { i ->
                    val key = n.optString(i)
                    val height = key.toIntOrNull() ?: 0
                    val q = qualities.optJSONObject(key) ?: return@mapNotNull null
                    val url = q.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Triple(height, url, q)
                }
            }.orEmpty().sortedByDescending { it.first }
            if (entries.isNotEmpty()) {
                Log.d("VidLink", "qualities shape: ${entries.map { it.first }}p for $mediaPage")
                return withJsonSubtitles(entries.map { (height, url, q) ->
                    val audio = listOf("languages", "language", "lang", "audio", "label", "title")
                        .mapNotNull { key -> q.optString(key).takeIf { it.isNotBlank() } }
                        .ifEmpty { listOfNotNull(stream.optString("languages").takeIf { it.isNotBlank() }) }
                        .joinToString(", ")
                        .let { LinkNaming.languageLabel(it) }
                    RawStream(
                        serverId = spec.id,
                        serverName = spec.name,
                        url = url,
                        isM3u8 = false,
                        referer = null,
                        qualityHint = height,
                        audioLabel = audio,
                        extraHeaders = vidlinkPlaybackHeaders(q),
                    )
                }, resolved, mediaPage)
            }
            Log.w("VidLink", "qualities present but no usable urls (keys=${namesOf(qualities)})")
        }

        val masterUrl = stream.optString("playlist").takeIf { it.isNotBlank() }
            ?: resolved.optString("url").takeIf { it.isNotBlank() }
            ?: run {
                Log.w("VidLink", "no qualities/playlist/url; stream keys=${namesOf(stream)} root keys=${namesOf(resolved)}")
                return emptyList()
            }

        val masterText = withTimeoutOrNull(6_000L) {
            catching {
                app.get(masterUrl, timeout = 6, headers = vidlinkHeaders(mediaPage)).text
            }.getOrNull()
        }
        val master = ManifestKit.parseMaster(masterText, masterUrl)
        val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
        val label = master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty()

        return withJsonSubtitles(listOf(
            RawStream(
                serverId = spec.id,
                serverName = spec.name,
                url = masterUrl,
                isM3u8 = master != null || masterUrl.contains(".m3u8", ignoreCase = true),
                referer = null,
                qualityHint = height,
                audioLabel = label,
                inlineManifest = masterText?.takeIf { master != null },
                extraHeaders = VIDLINK_PLAYER_HEADERS,
            )
        ), resolved, mediaPage)
    }
}
