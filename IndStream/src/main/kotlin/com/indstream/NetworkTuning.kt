package com.indstream

import com.lagradost.cloudstream3.app
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONObject

/**
 * Optional network escape hatches. Both features are off by default and can be
 * enabled from Settings > Network; toggling them takes effect immediately.
 */
object NetworkTuning {

    fun install() {
        val current = app.baseClient
        val builder = current.newBuilder().dns(CloudflareDns)
        if (current.interceptors.none { it is GitHubProxyInterceptor }) {
            builder.addInterceptor(GitHubProxyInterceptor())
        }
        app.baseClient = builder.build()
    }
}

object GitHubProxy {
    private const val PROXY_BASE = "https://ghproxy.net/"
    private val HOSTS = setOf(
        "github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "codeload.github.com",
        "gist.githubusercontent.com",
    )

    fun rewrite(url: String, enabled: Boolean = Settings.githubProxyEnabled()): String {
        if (!enabled || url.startsWith(PROXY_BASE)) return url
        val parsed = runCatching { URI(url) }.getOrNull() ?: return url
        if (parsed.scheme !in setOf("http", "https")) return url
        val host = parsed.host?.lowercase() ?: return url
        return if (host in HOSTS) PROXY_BASE + url else url
    }
}

class GitHubProxyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val rewritten = GitHubProxy.rewrite(request.url.toString())
        if (rewritten == request.url.toString()) return chain.proceed(request)
        return chain.proceed(request.newBuilder().url(rewritten).build())
    }
}

/** DNS-over-HTTPS resolver backed by Cloudflare's 1.1.1.1 JSON endpoint. */
object CloudflareDns : Dns {
    private const val ENDPOINT = "https://1.1.1.1/dns-query"
    private const val CACHE_MS = 5 * 60_000L
    private val ipv4 = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
    private val cache = ConcurrentHashMap<String, Entry>()

    private data class Entry(val addresses: List<InetAddress>, val expiresAt: Long)

    override fun lookup(hostname: String): List<InetAddress> {
        if (!Settings.cloudflareDnsEnabled() || hostname.contains(':') || ipv4.matches(hostname)) {
            return Dns.SYSTEM.lookup(hostname)
        }
        cache[hostname]?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let {
            return it.addresses
        }
        val resolved = (query(hostname, "A") + query(hostname, "AAAA")).distinct()
        if (resolved.isEmpty()) return Dns.SYSTEM.lookup(hostname)
        cache[hostname] = Entry(resolved, System.currentTimeMillis() + CACHE_MS)
        return resolved
    }

    private fun query(hostname: String, type: String): List<InetAddress> {
        val encoded = URLEncoder.encode(hostname, "UTF-8")
        val connection = runCatching {
            URL("$ENDPOINT?name=$encoded&type=$type").openConnection() as HttpURLConnection
        }.getOrNull() ?: return emptyList()
        return try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/dns-json")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val answers = JSONObject(body).optJSONArray("Answer") ?: return emptyList()
            (0 until answers.length()).mapNotNull { index ->
                val answer = answers.optJSONObject(index) ?: return@mapNotNull null
                val data = answer.optString("data").trim()
                if (data.isBlank()) null else runCatching { InetAddress.getByName(data) }.getOrNull()
            }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { connection.disconnect() }
        }
    }
}
