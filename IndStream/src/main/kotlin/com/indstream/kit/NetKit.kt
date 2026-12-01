package com.indstream.kit

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.HttpKit
import com.indstream.ManifestKit
import com.indstream.RawStream
internal inline fun <T> catching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (t: Throwable) {
        Result.failure(t)
    }

internal suspend fun fetchText(
    url: String,
    referer: String? = null,
    timeoutSec: Long = 10,
    headers: Map<String, String> = emptyMap(),
): String? = withTimeoutOrNull(timeoutSec * 1000L) {
    catching {
        app.get(url, timeout = timeoutSec, headers = okHeaders(referer) + headers).text
    }.getOrNull()
}

internal fun okHeaders(referer: String? = null): Map<String, String> {
    val h = LinkedHashMap<String, String>()
    h["User-Agent"] = HttpKit.userAgent
    if (!referer.isNullOrBlank()) h["Referer"] = referer
    return h
}

internal fun relUrl(base: String, path: String): String = ManifestKit.resolveUrl(base, path)

internal fun htmlLooksLikeChallenge(html: String): Boolean =
    html.contains("cf-chl", true) || html.contains("Just a moment", true) ||
        html.contains("Enable JavaScript", true) && html.length < 20_000

internal fun extractBalancedJson(text: String, start: Int): String? {
    if (start >= text.length || text[start] != '{') return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until text.length) {
        val c = text[i]
        if (escaped) { escaped = false; continue }
        if (inString) {
            when (c) {
                '\\' -> escaped = true
                '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{' -> depth++
            '}' -> { depth--; if (depth == 0) return text.substring(start, i + 1) }
        }
    }
    return null
}

/** Runs [body] over [items] in small chunks, returning the first non-null result. */
internal suspend fun firstSuccessParallel(
    items: List<String>,
    limit: Int = 2,
    body: suspend (String) -> List<RawStream>?,
): List<RawStream>? =
    if (items.isEmpty()) null
    else coroutineScope {
        items.chunked(limit).firstNotNullOfOrNull { chunk ->
            chunk.map { item -> async { runCatching { body(item) }.getOrNull() } }
                .awaitAll()
                .firstNotNullOfOrNull { it }
        }
    }

internal fun namesOf(obj: org.json.JSONObject): String =
    obj.names()?.let { n ->
        (0 until n.length()).joinToString(",") { key -> sanitizeToken(n.optString(key)) }
    } ?: "none"

internal fun safeSnippet(text: String): String = sanitizeToken(text).take(40)

internal fun sanitizeToken(s: String): String = s.filterNot { it.isISOControl() }.take(64)

internal fun hexToBytes(hex: String): ByteArray {
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
}

private val IMAGE_SEGMENT = Regex("""\.(?:jpe?g|png|webp|gif|avif)(?:[?#]|$)""", RegexOption.IGNORE_CASE)

internal val gdMirrorAdMarker = Regex(
    """(tiktokcdn\.com|ad-site|tplv-|\.woff2(?:[?#]|$)|dailytechdiscovery\.cyou)""",
    RegexOption.IGNORE_CASE,
)

internal fun isImageSegment(value: String): Boolean =
    IMAGE_SEGMENT.containsMatchIn(value) || gdMirrorAdMarker.containsMatchIn(value)

private val BASE64_URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

internal fun base64Url(bytes: ByteArray): String {
    val out = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val has1 = i + 1 < bytes.size
        val has2 = i + 2 < bytes.size
        val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
        out.append(BASE64_URL_ALPHABET[b0 ushr 2])
        out.append(BASE64_URL_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
        if (!has1) break
        out.append(BASE64_URL_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
        if (!has2) break
        out.append(BASE64_URL_ALPHABET[b2 and 0x3F])
        i += 3
    }
    return out.toString()
}
