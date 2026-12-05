package com.indstream.util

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

object PlaybackHeaders {

    fun forStream(referer: String?, extraHeaders: Map<String, String> = emptyMap()): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = HttpKit.userAgent
        extraHeaders.forEach { (key, value) ->
            if (value.isNotBlank()) headers[key] = value
        }
        val effectiveReferer = header(headers, "Referer") ?: referer?.takeIf { it.isNotBlank() }
        if (effectiveReferer != null && header(headers, "Referer") == null) {
            headers["Referer"] = effectiveReferer
        }
        if (header(headers, "Origin") == null) {
            originOf(effectiveReferer)?.let { headers["Origin"] = it }
        }
        return headers
    }

    fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun originOf(value: String?): String? {
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port
        return if (port > 0) "$scheme://$host:$port" else "$scheme://$host"
    }
}
