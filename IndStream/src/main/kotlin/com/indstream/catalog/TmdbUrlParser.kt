package com.indstream.catalog

object TmdbUrlParser {
    private val tmdbWebUrl = Regex("""themoviedb\.org/(movie|tv)/(\d+)""")
    private val imdbWebUrl = Regex("""imdb\.com/title/(tt\d+)""")
    private val imdbEpisodeUrl = Regex("""imdb\.com/title/(tt\d+)/season/(\d+)/episode/(\d+)""")

    data class TitleRef(val tmdbId: Int?, val imdbId: String?, val type: String?)

    fun parseTitleUrl(url: String?): TitleRef? {
        if (url.isNullOrBlank()) return null
        val imdb = param(url, "imdb")?.takeIf { it.startsWith("tt") }
            ?: imdbWebUrl.find(url)?.groupValues?.get(1)
        val tmdb = param(url, "tmdb")?.toIntOrNull()
            ?: tmdbWebUrl.find(url)?.groupValues?.get(2)?.toIntOrNull()
        if (tmdb == null && imdb == null) return null
        val rawType = param(url, "type")
            ?: tmdbWebUrl.find(url)?.groupValues?.get(1)
            ?: if (url.contains("/season/")) "tv" else null
        return TitleRef(tmdb, imdb, rawType?.let { normType(it) })
    }

    fun parseSeasonEpisode(url: String): Pair<Int, Int> {
        Regex("""themoviedb\.org/tv/\d+/season/(\d+)/episode/(\d+)""").find(url)?.let {
            return (it.groupValues[1].toIntOrNull() ?: -1) to (it.groupValues[2].toIntOrNull() ?: -1)
        }
        imdbEpisodeUrl.find(url)?.let {
            return (it.groupValues[2].toIntOrNull() ?: -1) to (it.groupValues[3].toIntOrNull() ?: -1)
        }
        return -1 to -1
    }

    fun tmdbUrl(tmdbId: Int, type: String, imdbId: String?): String {
        val path = if (normType(type) == "movie") "movie" else "tv"
        return "https://www.themoviedb.org/$path/$tmdbId" +
            (imdbId?.takeIf { it.startsWith("tt") }?.let { "?imdb=$it" } ?: "")
    }

    fun tmdbEpisodeUrl(tmdbId: Int, imdbId: String?, season: Int, episode: Int): String {
        val base = "https://www.themoviedb.org/tv/$tmdbId/season/$season/episode/$episode"
        return base + (imdbId?.takeIf { it.startsWith("tt") }?.let { "?imdb=$it" } ?: "")
    }
    fun imdbUrl(imdbId: String, type: String, tmdbId: Int?): String {
        val t = normType(type)
        val base = "https://www.imdb.com/title/$imdbId/"
        return if (tmdbId != null && tmdbId > 0) "$base?tmdb=$tmdbId&type=$t" else "$base?type=$t"
    }

    fun imdbEpisodeUrl(imdbId: String, season: Int, episode: Int, tmdbId: Int?): String {
        val base = "https://www.imdb.com/title/$imdbId/season/$season/episode/$episode/"
        return if (tmdbId != null && tmdbId > 0) "$base?tmdb=$tmdbId&type=tv" else "$base?type=tv"
    }

    fun normType(t: String?): String = if (t == "movie") "movie" else "tv"

    private fun param(url: String, key: String): String? =
        Regex("""[?&]$key=([^&#]+)""").find(url)?.groupValues?.get(1)
}
