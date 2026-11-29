package com.indstream

import com.lagradost.cloudstream3.app
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer

/**
 * Keeps source scraping from competing with playback. Only text responses are capped;
 * manifests, segments and other media requests pass through untouched.
 */
object ScrapeBandwidth {
    internal const val MAX_TEXT_RESPONSE_BYTES = 1_500_000L
    internal const val MAX_WINDOW_BYTES = 4_000_000L
    internal const val WINDOW_MS = 10_000L
    internal const val MIN_REQUEST_RESERVE = 32 * 1024L

    private val installLock = Any()
    private val budgetLock = Any()
    private var windowStartedAt = 0L
    private var windowUsed = 0L

    private val rateLock = Any()
    private var nextAvailableNanos = 0L
    private var lastRate = -1L

    private val EXEMPT_HOSTS = setOf(
        "api.themoviedb.org",
        "image.tmdb.org",
        "api.github.com",
        "github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
    )

    private val MEDIA_PATH = Regex(
        """\.(?:m3u8|mpd|ts|m4s|mp4|webm|key|vtt|srt|ass|ssa|jpg|jpeg|png|webp|gif|avif)(?:$|[?#])|""" +
            """/(?:master|index|playlist|manifest)(?:$|[?#])|""" +
            """/(?:hls|hls2|dash)(?:/|$|[?#])""",
        RegexOption.IGNORE_CASE,
    )

    /** Installs one limiter on CloudStream's shared client. Safe to call from every plugin load. */
    fun install() {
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

    internal fun isMediaUrl(url: String): Boolean = MEDIA_PATH.containsMatchIn(url)

    internal fun shouldLimit(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host !in EXEMPT_HOSTS
    }

    internal fun isTextContentType(contentType: String?): Boolean {
        val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return type.startsWith("text/") ||
            type == "application/json" ||
            type.endsWith("+json") ||
            type == "application/xml" ||
            type.endsWith("+xml") ||
            type == "application/javascript" ||
            type == "application/x-www-form-urlencoded"
    }

    internal fun hasBudget(bytes: Long = MIN_REQUEST_RESERVE): Boolean = synchronized(budgetLock) {
        rollWindow()
        windowUsed + bytes.coerceAtLeast(0L) <= MAX_WINDOW_BYTES
    }

    internal fun rateBytesPerSecond(): Long {
        val mbps = Settings.bandwidthLimitMbps()
        return if (mbps <= 0) 0L else mbps.toLong() * 1024L * 1024L
    }

    /** Shared token-bucket reservation so parallel scrapes share one limit. */
    internal fun throttle(bytes: Long, bytesPerSecond: Long) {
        if (bytes <= 0L || bytesPerSecond <= 0L) return
        val waitUntil: Long
        synchronized(rateLock) {
            val now = System.nanoTime()
            if (lastRate != bytesPerSecond || nextAvailableNanos < now) {
                lastRate = bytesPerSecond
                nextAvailableNanos = now
            }
            val start = maxOf(now, nextAvailableNanos)
            waitUntil = start + bytes * 1_000_000_000L / bytesPerSecond
            nextAvailableNanos = waitUntil
        }
        val waitMs = (waitUntil - System.nanoTime()) / 1_000_000L
        if (waitMs > 0L) {
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    internal fun charge(bytes: Long): Boolean {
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

    internal fun limited(
        source: Source,
        bytesPerSecond: Long = 0L,
        onCharge: (Long) -> Boolean = ::charge,
    ): Source =
        object : ForwardingSource(source) {
            private var read = 0L
            private var exhausted = false

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (exhausted) return -1L
                val allowed = minOf(byteCount, MAX_TEXT_RESPONSE_BYTES - read)
                if (allowed <= 0L) return -1L
                val count = super.read(sink, allowed)
                if (count > 0L) {
                    read += count
                    throttle(count, bytesPerSecond)
                    if (!onCharge(count)) exhausted = true
                }
                return count
            }
        }

    internal fun resetForTests() {
        synchronized(budgetLock) {
            windowStartedAt = 0L
            windowUsed = 0L
        }
        synchronized(rateLock) {
            nextAvailableNanos = 0L
            lastRate = -1L
        }
    }
}

internal class ScrapeBandwidthInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (!ScrapeBandwidth.shouldLimit(chain.request().url.toString())) {
            return chain.proceed(chain.request())
        }
        val response = chain.proceed(chain.request())
        val body = response.body
        if (!ScrapeBandwidth.isTextContentType(body.contentType()?.toString())) return response
        val limited = ScrapeBandwidth.limited(
            body.source(),
            onCharge = { bytes ->
                ScrapeBandwidth.charge(bytes)
                true
            },
            bytesPerSecond = ScrapeBandwidth.rateBytesPerSecond(),
        ).buffer()
        return response.newBuilder()
            .body(limited.asResponseBody(body.contentType(), body.contentLength()))
            .build()
    }
}
