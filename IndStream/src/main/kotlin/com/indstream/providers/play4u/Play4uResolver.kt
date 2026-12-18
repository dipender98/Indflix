package com.indstream.providers.play4u

import com.indstream.Config
import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object Play4uResolver : ProviderResolver {

    override val id = "play4u"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "play4u page"
    override val missMessage = "play4u returned no playable stream (soft miss, no breaker trip)"

    private const val ORIGIN = "https://play4u.org"
    private const val SEAL_KEY = "pa4u-stream-seal-v1"
    private const val SEAL_PREFIX = "pa!~"
    private const val K_SEAL = "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"
    private const val PLAY_MARKER = "__PA_PLAY__"

    private val STREAM_URL_RE = Regex(""""m3u8_url"\s*:\s*"([^"]+)"""")
    private val TARGET_RE = Regex("^[0-9a-fA-F]{64}$")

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

    /** The watch page carries the stream list in a `__PA_PLAY__ = {...}` blob, sealed behind a key. */
    internal fun streamUrls(html: String?): List<String> {
        val out = mutableListOf<String>()
        val seen = HashSet<String>()
        fun add(value: String?) {
            val url = paDecode(value)
            if (!url.isNullOrBlank() && seen.add(url)) out += url
        }
        val play = unlockPlay(playFromHtml(html))
        val streams = play?.optJSONArray("streams")
        if (streams != null) {
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                add(stream.optString("m3u8_url").takeIf { it.isNotBlank() })
                add(stream.optString("m3u8Url").takeIf { it.isNotBlank() })
            }
        }
        // Older page shape: plain sealed urls anywhere in the markup.
        play4uStreamUrls(html).forEach { add(it) }
        return out
    }

    internal fun playFromHtml(html: String?): JSONObject? {
        val text = html ?: return null
        var from = 0
        while (from < text.length) {
            val marker = text.indexOf(PLAY_MARKER, from)
            if (marker < 0) return null
            from = marker + PLAY_MARKER.length
            val eq = text.indexOf('=', from)
            if (eq < 0 || eq - from > 40) continue
            var start = eq + 1
            while (start < text.length && text[start].isWhitespace()) start++
            if (start >= text.length || text[start] != '{') continue
            val raw = extractBalancedJson(text, start) ?: continue
            val parsed = catching { JSONObject(raw) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    internal fun extractBalancedJson(text: String, startIndex: Int): String? {
        var start = startIndex
        if (start < 0) start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (escaped) { escaped = false; continue }
            if (ch == '\\' && inString) { escaped = true; continue }
            if (ch == '"') { inString = !inString; continue }
            if (inString) continue
            if (ch == '{') depth++
            else if (ch == '}') {
                depth--
                if (depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }

    private fun unlockPlay(play: JSONObject?): JSONObject? {
        if (play == null) return play
        val k = play.optJSONObject("k")
        if (k != null) {
            val patches = unsealK(k)
            if (patches != null) applyPatches(play, patches)
        }
        return play
    }

    /**
     * Recovers the seal nonce by brute force (sha256(salt+nonce) == target), derives the
     * stream key and decrypts the sealed patch list with a counter-mode xor stream.
     */
    internal fun unsealK(k: JSONObject?): JSONArray? {
        if (k == null) return null
        val salt = k.optString("s")
        val target = k.optString("c")
        val sealed = k.optString("b")
        if (salt.isBlank() || target.isBlank() || sealed.isBlank()) return null
        val max = k.optInt("m", 150_000).let { if (it > 0) it else 150_000 }
        val nonce = findNonce(salt, target, max)
        if (nonce < 0) return null
        val key = sha256("$salt:$nonce:$K_SEAL".toByteArray(Charsets.UTF_8))
        val raw = base64DecodeLenient(sealed) ?: return null
        if (raw.isEmpty()) return null
        val plain = ByteArray(raw.size)
        var block = 0
        var offset = 0
        while (offset < raw.size) {
            val counter = byteArrayOf(
                (block ushr 24).toByte(), (block ushr 16).toByte(),
                (block ushr 8).toByte(), block.toByte(),
            )
            val stream = sha256(key + counter)
            val end = minOf(offset + 32, raw.size)
            for (i in offset until end) {
                plain[i] = (raw[i].toInt() xor stream[i - offset].toInt()).toByte()
            }
            block++
            offset += 32
        }
        val text = String(plain, Charsets.UTF_8).trimEnd('\u0000')
        return catching { JSONArray(text) }.getOrNull()
    }

    internal fun findNonce(salt: String, targetHex: String, max: Int): Int {
        if (!TARGET_RE.matches(targetHex)) return -1
        val target = ByteArray(32)
        for (i in 0 until 32) {
            target[i] = targetHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        val saltBytes = salt.toByteArray(Charsets.UTF_8)
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var n = 0
        while (n <= max) {
            md.update(saltBytes)
            md.update(n.toString().toByteArray(Charsets.UTF_8))
            val digest = md.digest()
            if (digest.contentEquals(target)) return n
            n++
        }
        return -1
    }

    internal fun applyPatches(root: JSONObject, patches: JSONArray) {
        for (i in 0 until patches.length()) {
            val entry = patches.optJSONArray(i) ?: continue
            if (entry.length() < 2) continue
            val path = entry.optJSONArray(0) ?: continue
            if (path.length() < 2 || path.optString(0) != "p") continue
            setPath(root, path, entry.opt(1))
        }
    }

    private fun setPath(root: JSONObject, path: JSONArray, value: Any?) {
        var current: Any = root
        for (j in 1 until path.length() - 1) {
            val key = path.get(j)
            val nextIsIndex = path.get(j + 1) is Number
            current = when (val cur = current) {
                is JSONObject -> {
                    val name = key.toString()
                    val child = cur.opt(name)
                    if (child is JSONObject || child is JSONArray) child
                    else (if (nextIsIndex) JSONArray() else JSONObject()).also { cur.put(name, it) }
                }
                is JSONArray -> {
                    val idx = (key as? Number)?.toInt() ?: return
                    while (cur.length() <= idx) cur.put(JSONObject())
                    val child = cur.get(idx)
                    if (child is JSONObject || child is JSONArray) child
                    else (if (nextIsIndex) JSONArray() else JSONObject()).also { cur.put(idx, it) }
                }
                else -> return
            }
        }
        val leaf = path.get(path.length() - 1).toString()
        if (current is JSONObject) current.put(leaf, value)
    }

    private fun sha256(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)

    private fun base64DecodeLenient(text: String): ByteArray? {
        val clean = text.trim().replace(Regex("\\s"), "")
        if (clean.isEmpty()) return null
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return catching { java.util.Base64.getDecoder().decode(padded) }.getOrNull()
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

        // The proof-of-work nonce search is CPU-bound; keep it off the calling thread.
        val urls = withContext(Dispatchers.Default) { streamUrls(html) }
        if (urls.isEmpty()) {
            Log.w("IndStream", "${spec.id}: no stream urls on watch page")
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
