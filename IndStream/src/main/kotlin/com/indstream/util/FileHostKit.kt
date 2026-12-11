package com.indstream.util

import com.indstream.util.Base64Kit
import com.indstream.util.ManifestKit
import com.lagradost.cloudstream3.app
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import kotlinx.coroutines.withTimeoutOrNull

internal data class HostMedia(
    val url: String,
    val isM3u8: Boolean,
    val height: Int = 0,
)

internal data class HostProbe(
    val master: String,
    val height: Int,
    val audioLabel: String,
)

internal object FileHostKit {

    fun hostOf(url: String): String =
        url.substringAfter("://", url).substringBefore('/').substringBefore('?').lowercase()

    fun isImageOnlyHls(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("proxy.vidbolt.xyz") ||
            u.contains("hanerix.com") ||
            u.contains("morencius.com") ||
            u.contains("dailytechdiscovery.cyou") ||
            (u.contains("hscow.com") && (u.contains("/myhls/") || u.contains("/hls_mps/")))
    }

    fun prettyHost(name: String): String {
        val key = name.lowercase().replace(" ", "")
        return when {
            key.contains("streamhg") || key.contains("hanerix") -> "StreamHG"
            key.contains("earnvids") || key.contains("morencius") ||
                key.contains("minochinos") || key.contains("callistanise") -> "EarnVids"
            key.contains("byse") -> "Byse"
            key.contains("mixdrop") -> "MixDrop"
            key.contains("dood") || key.contains("playmogo") -> "DoodStream"
            key.contains("lulustream") || key.contains("lplaygo") -> "LuluStream"
            key.contains("voe") -> "Voe"
            key.contains("streamhide") -> "StreamHide"
            key.contains("streamsb") -> "StreamSB"
            key.contains("nuvorel") || key.contains("rubystm") -> "Ruby"
            else -> name.trim().replaceFirstChar { it.uppercase() }
        }
    }

    fun unpack(html: String): String? = runCatching { unpackPacked(html) }.getOrNull()

    private fun unpackPacked(html: String): String? {
        val start = html.indexOf("eval(function(p,a,c,k,e,d)")
        if (start < 0) return null
        val match = Regex("""\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)""")
            .find(html.substring(start)) ?: return null
        val body = unescapeJs(match.groupValues[1])
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val words = match.groupValues[4].split('|')
        if (radix < 2) return null
        fun keyOf(n: Int): String {
            var value = n
            var key = ""
            do {
                val digit = value % radix
                key = (if (digit > 35) (digit + 29).toChar() else Character.forDigit(digit, 36)) + key
                value /= radix
            } while (value > 0)
            return key
        }
        var text = body
        for (i in count - 1 downTo 0) {
            val replacement = words.getOrNull(i).orEmpty()
            if (replacement.isEmpty()) continue
            text = Regex("\\b${Regex.escape(keyOf(i))}\\b")
                .replace(text, java.util.regex.Matcher.quoteReplacement(replacement))
        }
        return text
    }

    fun unescapeJs(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch != '\\' || i + 1 >= value.length) {
                out.append(ch)
                i++
                continue
            }
            when (val escaped = value[i + 1]) {
                '\\' -> out.append('\\')
                '\'' -> out.append('\'')
                '"' -> out.append('"')
                '/' -> out.append('/')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'x' -> {
                    out.append(value.substring(i + 2, minOf(i + 4, value.length)).toIntOrNull(16)?.toChar() ?: escaped)
                    i += 2
                }
                'u' -> {
                    out.append(value.substring(i + 2, minOf(i + 6, value.length)).toIntOrNull(16)?.toChar() ?: escaped)
                    i += 4
                }
                else -> out.append(escaped)
            }
            i += 2
        }
        return out.toString()
    }

    fun absolutize(base: String, ref: String): String {
        if (ref.startsWith("http", ignoreCase = true)) return ref
        if (ref.startsWith("//")) return "https:$ref"
        return runCatching { java.net.URI(base).resolve(ref).toString() }.getOrNull()
            ?.takeIf { it.startsWith("http") } ?: ManifestKit.resolveUrl(base, ref)
    }

    fun packedHlsUrls(html: String, base: String): List<String> {
        val text = unpack(html) ?: html
        return listOf("hls4", "hls3", "hls2").mapNotNull { tag ->
            Regex(""""$tag"\s*:\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() }
                ?.let { absolutize(base, it.replace("\\/", "/")) }
        }.distinct()
    }

    fun mixdropUrl(html: String): String? {
        val text = unpack(html) ?: html
        val raw = Regex("""MDCore\.wurl\s*=\s*["']([^"']+)["']""").find(text)?.groupValues?.get(1)
            ?: return null
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http", ignoreCase = true) -> raw
            else -> null
        }
    }

    fun byseMedia(json: String): List<HostMedia>? {
        val root = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return null
        val playback = root.optJSONObject("playback") ?: return null
        val decrypted = decryptBysePlayback(playback) ?: return null
        val sources = runCatching { org.json.JSONObject(decrypted).optJSONArray("sources") }.getOrNull()
            ?: return null
        val out = ArrayList<HostMedia>(sources.length())
        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            val url = source.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
            val height = source.optInt("height", 0).takeIf { it > 0 }
                ?: ManifestKit.resolutionFromUrl(url)
            val hls = source.optString("mime_type").contains("mpegurl", true) ||
                url.contains(".m3u8", true)
            out += HostMedia(url, hls, height)
        }
        return out
    }

    private fun decryptBysePlayback(playback: org.json.JSONObject): String? = runCatching {
        if (!playback.optString("algorithm").equals("AES-256-GCM", true)) return null
        val parts = playback.optJSONArray("key_parts") ?: return null
        val version = playback.optString("version").toIntOrNull() ?: return null
        val indices = if (version in 1..20) listOf(version, 31 - version)
        else (1..parts.length()).toList()
        val key = indices
            .mapNotNull { index -> parts.optString(index - 1).takeIf { it.isNotEmpty() } }
            .map { decodeBase64Url(it) }
            .fold(ByteArray(0)) { acc, part -> acc + part }
        val iv = decodeBase64Url(playback.getString("iv"))
        val payload = decodeBase64Url(playback.getString("payload"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        String(cipher.doFinal(payload), Charsets.UTF_8)
    }.getOrNull()

    private fun decodeBase64Url(value: String): ByteArray =
        Base64Kit.decode(value.trim().replace('-', '+').replace('_', '/'))

    suspend fun doodMedia(pageHtml: String, pageUrl: String, headers: Map<String, String>): List<HostMedia> {
        val passPath = Regex("""(/pass_md5/[^'"\s]+)""").find(pageHtml)?.groupValues?.get(1)
            ?: return emptyList()
        val token = Regex("""token=([^&'"\s]+)""").find(pageHtml)?.groupValues?.get(1)
            ?: return emptyList()
        val passUrl = absolutize(pageUrl, passPath)
        val base = withTimeoutOrNull(6_000L) {
            runCatching { app.get(passUrl, timeout = 6, headers = headers).text }.getOrNull()
        }?.trim()?.takeIf { it.startsWith("http") } ?: return emptyList()
        val suffix = (1..10).map { RANDOM[Random.nextInt(RANDOM.length)] }.joinToString("")
        val expiry = System.currentTimeMillis() + 3_600_000L
        val url = "$base$suffix?token=$token&expiry=$expiry"
        return listOf(HostMedia(url, false, ManifestKit.resolutionFromUrl(url)))
    }

    suspend fun probeHls(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long = 6,
    ): HostProbe? {
        val master = fetchPlaylist(url, headers, timeoutSec) ?: return null
        if (!master.contains("#EXTM3U", true)) return null
        val isMaster = master.contains("#EXT-X-STREAM-INF", true)
        val variants = master.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .take(6)
            .toList()
        if (variants.isEmpty()) return null
        if (!isMaster) {
            val segment = ManifestKit.resolveUrl(url, variants.first())
            return if (probeSegment(segment, headers)) {
                HostProbe(master, ManifestKit.bestHeightOf(master, url), manifestAudioLabel(master))
            } else {
                null
            }
        }
        for (variant in variants) {
            val childUrl = ManifestKit.resolveUrl(url, variant)
            val child = fetchPlaylist(childUrl, headers, timeoutSec) ?: continue
            val segmentLine = child.lineSequence().map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
            val segment = ManifestKit.resolveUrl(childUrl, segmentLine)
            if (segmentPlayable(segment, headers)) {
                return HostProbe(master, ManifestKit.bestHeightOf(master, url), manifestAudioLabel(master))
            }
        }
        return null
    }

    suspend fun probeSegment(url: String, headers: Map<String, String>): Boolean =
        segmentPlayable(url, headers) || segmentPlayable(url, withoutPlaybackHeaders(headers))

    fun withoutPlaybackHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !it.equals("Referer", true) && !it.equals("Origin", true) }

    private suspend fun fetchPlaylist(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): String? = fetchText(url, null, timeoutSec, headers)
        ?: fetchText(url, null, timeoutSec, withoutPlaybackHeaders(headers))

    private suspend fun segmentPlayable(url: String, headers: Map<String, String>): Boolean =
        withTimeoutOrNull(4_000L) {
            runCatching {
                val response = app.get(
                    url,
                    timeout = 4,
                    headers = headers + mapOf("Range" to "bytes=0-2047", "Accept-Encoding" to "identity"),
                )
                if (response.code !in 200..299) return@runCatching false
                val type = response.headers["Content-Type"].orEmpty().lowercase()
                if (type.startsWith("image/") || type.startsWith("font/") ||
                    type.contains("text/html") || type.contains("json")
                ) {
                    return@runCatching false
                }
                val head = response.body.byteStream().use { input ->
                    val buffer = ByteArray(2048)
                    val read = input.read(buffer)
                    if (read <= 0) ByteArray(0) else buffer.copyOf(read)
                }
                segmentHeadLooksPlayable(head)
            }.getOrDefault(false)
        } ?: false

    fun segmentHeadLooksPlayable(head: ByteArray): Boolean {
        if (head.isEmpty()) return false
        val text = String(head, Charsets.ISO_8859_1)
            .trimStart('\uFEFF', '\u0000', ' ', '\r', '\n', '\t')
        if (text.isEmpty()) return false
        return !text.startsWith("#EXTM3U") && !text.startsWith("<") &&
            !text.startsWith("{") && !text.startsWith("[") &&
            !text.startsWith("wOF2") && !text.startsWith("wOFF") &&
            !text.startsWith("OTTO") && !text.startsWith("ttcf") &&
            !text.startsWith("var ") && !text.startsWith("const ") &&
            !text.startsWith("let ") && !text.startsWith("function") &&
            !text.startsWith("(function") && !text.startsWith("!function") &&
            !text.startsWith("import ") && !text.startsWith("/*") &&
            !text.startsWith("//")
    }

    private const val RANDOM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
}
