package Test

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
    fun githubProxyRewritesRawAndWebGithubUrls() {
        val raw = "https://raw.githubusercontent.com/dipender98/Indflix/main/repo.json"
        val web = "https://github.com/dipender98/Indflix/raw/main/repo.json"
        assertTrue(GitHubProxy.rewrite(raw, enabled = true).startsWith("https://ghproxy.net/"))
        assertTrue(GitHubProxy.rewrite(web, enabled = true).startsWith("https://ghproxy.net/"))
        assertEquals(
            GitHubProxy.rewrite(raw, enabled = true),
            GitHubProxy.rewrite(GitHubProxy.rewrite(raw, enabled = true), enabled = true),
        )
    }
}
