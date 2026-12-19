package com.indstream.util

import com.indstream.Config

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import java.math.BigInteger
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

object HttpKit {

    const val DEFAULT_TIMEOUT = 12L
    private const val PROBE_FRONT_BYTES = 128L * 1024L
    private const val PROBE_TAIL_BYTES = 256L * 1024L

    val userAgent = Config.USER_AGENT
    val commonHeaders = mapOf("User-Agent" to userAgent)

    suspend fun <T> attempt(block: suspend () -> T): T? =
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }

    suspend fun get(url: String, timeout: Long = DEFAULT_TIMEOUT): String? {
        return withTimeoutOrNull(timeout * 1000L) {
            attempt { app.get(url, timeout = timeout, headers = commonHeaders).text }
        }
    }

    fun resolveUrl(base: String, path: String): String = ManifestKit.resolveUrl(base, path)

    suspend fun aliveCheck(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutSec: Long = 2,
        strict: Boolean = false,
    ): Boolean? = withTimeoutOrNull((timeoutSec + 1) * 1000L) {
        attempt {
            val headers = LinkedHashMap<String, String>().apply {
                put("User-Agent", userAgent)
                putAll(extraHeaders)
                if (!referer.isNullOrBlank() && !containsKey("Referer")) put("Referer", referer)
                put("Range", "bytes=0-0")
            }
            val code = app.get(url, timeout = timeoutSec, headers = headers).code
            when {
                code == 404 || code == 410 -> false
                code in 200..399 || code == 416 -> true
                strict -> false
                else -> null
            }
        }
    }

    private data class RangeFetch(val bytes: ByteArray, val total: Long?)

    suspend fun resolveHeight(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Int {
        if (url.isBlank() || url.contains(".m3u8", ignoreCase = true)) return 0
        val hdrs = LinkedHashMap<String, String>().apply {
            put("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) put("Referer", referer)
            putAll(extraHeaders)
        }
        return withTimeoutOrNull(6000L) {
            val front = fetchRange(url, "0-${PROBE_FRONT_BYTES - 1}", hdrs)
            val moov = front?.bytes?.let { findMoov(it) } ?: run {
                val total = front?.total ?: contentLength(url, hdrs) ?: return@withTimeoutOrNull 0
                if (total <= PROBE_FRONT_BYTES) return@withTimeoutOrNull 0
                val start = (total - PROBE_TAIL_BYTES).coerceAtLeast(0)
                fetchRange(url, "$start-${total - 1}", hdrs)?.bytes?.let { findMoov(it) }
                    ?: return@withTimeoutOrNull 0
            }
            heightFromMoov(moov)
        } ?: 0
    }

    private suspend fun fetchRange(url: String, range: String, hdrs: Map<String, String>): RangeFetch? {
        return withTimeoutOrNull(3000L) {
            attempt {
                val response = app.get(url, timeout = 3, headers = hdrs + mapOf("Range" to "bytes=$range"))
                val total = response.headers["Content-Range"]
                    ?.substringAfterLast('/')
                    ?.toLongOrNull()
                    ?.takeIf { it > 0 }
                RangeFetch(response.body.bytes(), total)
            }
        }
    }

    private suspend fun contentLength(url: String, hdrs: Map<String, String>): Long? {
        return withTimeoutOrNull(3000L) {
            attempt {
                val r = app.get(url, timeout = 3, headers = hdrs + mapOf("Range" to "bytes=0-0"))
                val cr = r.headers["Content-Range"]
                cr?.substringAfterLast('/')?.toLongOrNull()
                    ?: r.headers["Content-Length"]?.toLongOrNull()
            }
        }
    }

    private fun findMoov(data: ByteArray): ByteArray? {
        var i = 4
        while (i + 4 <= data.size) {
            val isMoov = data[i] == 'm'.code.toByte() && data[i + 1] == 'o'.code.toByte() &&
                data[i + 2] == 'o'.code.toByte() && data[i + 3] == 'v'.code.toByte()
            if (isMoov) {
                val start = i - 4
                val size = read32(data, start).toLong() and 0xFFFFFFFFL
                val end = when {
                    size == 0L -> data.size.toLong()
                    size == 1L -> if (i + 12 <= data.size) read64(data, i + 4) else -1L
                    size >= 8L -> start + size
                    else -> -1L
                }
                if (end in (start + 8L)..data.size.toLong()) {
                    return data.copyOfRange(start, end.toInt())
                }
            }
            i++
        }
        return null
    }

    private fun heightFromMoov(moov: ByteArray): Int {
        fun walk(start: Int, end: Int): Int {
            var i = start
            while (i + 8 <= end) {
                val size = read32(moov, i)
                if (size < 8 || i + size > end) return 0
                val type = String(moov, i + 4, 4, Charsets.ISO_8859_1)
                if (type == "tkhd") {
                    val (w, h) = parseTkhdSize(moov, i, size)
                    if (h > 0) return ManifestKit.normalizeHeight(w, h)
                } else if (type == "moov" || type == "trak" || type == "mdia" || type == "minf" || type == "stbl") {
                    val h = walk(i + 8, i + size)
                    if (h > 0) return h
                }
                i += size
            }
            return 0
        }
        return walk(0, moov.size)
    }

    private fun parseTkhdSize(b: ByteArray, off: Int, size: Int): Pair<Int, Int> {
        if (size < 12) return 0 to 0
        val version = b[off + 8].toInt() and 0xFF
        val base = if (version == 1) 96 else 84
        if (off + base + 8 > b.size) return 0 to 0
        fun fixed(at: Int): Int {
            val raw = read32(b, at).toLong() and 0xFFFFFFFFL
            return (raw ushr 16).toInt().coerceAtLeast(0)
        }
        return fixed(off + base) to fixed(off + base + 4)
    }

    private fun read32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun read64(b: ByteArray, off: Int): Long =
        ((read32(b, off).toLong() and 0xFFFFFFFFL) shl 32) or
            (read32(b, off + 4).toLong() and 0xFFFFFFFFL)
}
