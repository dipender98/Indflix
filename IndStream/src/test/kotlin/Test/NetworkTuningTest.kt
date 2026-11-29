package Test

import com.indstream.CloudflareDns
import com.indstream.GitHubProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NetworkTuningTest {

    @Test
    fun githubProxyIsOffByDefaultAndLeavesNonGithubUrlsAlone() {
        val raw = "https://raw.githubusercontent.com/dipender98/Indflix/main/repo.json"
        assertEquals(raw, GitHubProxy.rewrite(raw, enabled = false))
        assertEquals(
            "https://api.themoviedb.org/3/search/movie",
            GitHubProxy.rewrite("https://api.themoviedb.org/3/search/movie", enabled = true),
        )
    }

    @Test
    fun blankCustomEndpointsUseBuiltInFallbacks() {
        assertEquals("https://1.1.1.1/dns-query", CloudflareDns.endpoint())
        assertEquals("https://ghproxy.net/", GitHubProxy.proxyBase())
    }

    @Test
    fun githubProxyAcceptsACustomProxyRoot() {
        val raw = "https://raw.githubusercontent.com/dipender98/Indflix/main/repo.json"
        assertEquals(
            "https://proxy.example/" + raw,
            GitHubProxy.rewrite(raw, enabled = true, proxyRoot = "https://proxy.example/"),
        )
    }

    @Test
    fun githubProxyRewritesPublicRawGithubUrls() {
        val raw = "https://raw.githubusercontent.com/dipender98/Indflix/main/repo.json"
        val gist = "https://gist.githubusercontent.com/user/id/raw/file.txt"
        assertTrue(GitHubProxy.rewrite(raw, enabled = true).startsWith("https://ghproxy.net/"))
        assertTrue(GitHubProxy.rewrite(gist, enabled = true).startsWith("https://ghproxy.net/"))
        assertEquals(
            GitHubProxy.rewrite(raw, enabled = true),
            GitHubProxy.rewrite(GitHubProxy.rewrite(raw, enabled = true), enabled = true),
        )
    }
}
