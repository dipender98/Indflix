package com.multimovies

import com.lagradost.cloudstream3.app
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer

/** Caps source HTML/JSON while leaving manifests and video requests alone. */
internal object ScrapeBandwidth {
    private const val MAX_TEXT_RESPONSE_BYTES = 1_500_000L
    private const val MAX_WINDOW_BYTES = 4_000_000L
    private const val WINDOW_MS = 10_000L
    private const val MIN_REQUEST_RESERVE = 32 * 1024L

    private val installLock = Any()
    private val budgetLock = Any()
    private var windowStartedAt = 0L
    private var windowUsed = 0L

    private val MEDIA_PATH = Regex(
        """\.(?:m3u8|mpd|ts|m4s|mp4|webm|key|vtt|srt|ass|ssa|jpg|jpeg|png|webp|gif|avif)(?:$|[?#])|""" +
            """/(?:master|index|playlist|manifest)(?:$|[?#])|""" +
            """/(?:hls|hls2|dash)(?:/|$|[?#])""",
        RegexOption.IGNORE_CASE,
    )

    fun installApp() {
        val current = app.baseClient
        if (current.interceptors.any { it.javaClass.simpleName == "ScrapeBandwidthInterceptor" }) return
        synchronized(installLock) {
            val latest = app.baseClient
            if (latest.interceptors.any { it.javaClass.simpleName == "ScrapeBandwidthInterceptor" }) return
            app.baseClient = latest.newBuilder()
                .addInterceptor(ScrapeBandwidthInterceptor())
                .build()
        }
    }

    fun isMediaUrl(url: String): Boolean = MEDIA_PATH.containsMatchIn(url)

    fun isTextContentType(contentType: String?): Boolean {
        val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return type.startsWith("text/") ||
            type == "application/json" ||
            type.endsWith("+json") ||
            type == "application/xml" ||
            type.endsWith("+xml") ||
            type == "application/javascript" ||
            type == "application/x-www-form-urlencoded"
    }

    fun hasBudget(bytes: Long = MIN_REQUEST_RESERVE): Boolean = synchronized(budgetLock) {
        rollWindow()
        windowUsed + bytes.coerceAtLeast(0L) <= MAX_WINDOW_BYTES
    }

    fun charge(bytes: Long): Boolean {
        if (bytes <= 0L) return true
        return synchronized(budgetLock) {
            rollWindow()
            windowUsed += bytes
            windowUsed <= MAX_WINDOW_BYTES
        }
    }

    private fun rollWindow() {
        val now = System.currentTimeMillis()
        if (windowStartedAt == 0L || now - windowStartedAt >= WINDOW_MS) {
            windowStartedAt = now
            windowUsed = 0L
        }
    }

    fun limited(source: Source, onCharge: (Long) -> Boolean = ::charge): Source =
        object : ForwardingSource(source) {
            private var read = 0L

            override fun read(sink: Buffer, byteCount: Long): Long {
                val allowed = minOf(byteCount, MAX_TEXT_RESPONSE_BYTES - read)
                if (allowed <= 0L) return -1L
                val count = super.read(sink, allowed)
                if (count > 0L) {
                    read += count
                    if (!onCharge(count)) throw IOException("scrape bandwidth window exhausted")
                }
                return count
            }
        }
}

internal class ScrapeBandwidthInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url.toString()
        if (!ScrapeBandwidth.isMediaUrl(url) && !ScrapeBandwidth.hasBudget()) {
            throw IOException("scrape bandwidth window exhausted")
        }
        val response = chain.proceed(chain.request())
        val body = response.body
        if (!ScrapeBandwidth.isTextContentType(body.contentType()?.toString())) return response
        val limited = ScrapeBandwidth.limited(body.source()).buffer()
        return response.newBuilder()
            .body(limited.asResponseBody(body.contentType(), body.contentLength()))
            .build()
    }
}
