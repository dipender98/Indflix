package com.indstream

import com.lagradost.cloudstream3.app
import java.net.URI
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Optional GitHub escape hatch. The proxy is off by default and can be enabled
 * from Settings > Network; toggling it takes effect immediately.
 */
object NetworkTuning {

    fun install() {
        val current = app.baseClient
        if (current.interceptors.any { it is GitHubProxyInterceptor }) return
        app.baseClient = current.newBuilder()
            .addInterceptor(GitHubProxyInterceptor())
            .build()
    }
}

object GitHubProxy {
    private const val DEFAULT_PROXY = "https://ghproxy.net/"
    private val HOSTS = setOf(
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "codeload.github.com",
        "gist.githubusercontent.com",
    )

    fun proxyBase(): String {
        val custom = Settings.customGithubProxy().trim()
        val base = custom.ifBlank { DEFAULT_PROXY }
        return if (base.endsWith("/")) base else "$base/"
    }

    fun rewrite(
        url: String,
        enabled: Boolean = Settings.githubProxyEnabled(),
        proxyRoot: String = proxyBase(),
    ): String {
        if (!enabled || url.startsWith(proxyRoot)) return url
        val parsed = runCatching { URI(url) }.getOrNull() ?: return url
        if (parsed.scheme !in setOf("http", "https")) return url
        val host = parsed.host?.lowercase() ?: return url
        return if (host in HOSTS) proxyRoot + url else url
    }
}

class GitHubProxyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val rewritten = GitHubProxy.rewrite(request.url.toString())
        if (rewritten == request.url.toString()) return chain.proceed(request)
        val proxied = chain.proceed(request.newBuilder().url(rewritten).build())
        if (proxied.isSuccessful) return proxied
        proxied.close()
        return chain.proceed(request)
    }
}
