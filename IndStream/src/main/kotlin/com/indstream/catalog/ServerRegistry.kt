package com.indstream.catalog

enum class ServerIdType { TMDB, IMDB }

enum class ServerSpeed { VERY_FAST, FAST, NORMAL, SLOW }

enum class ServerTier { STREAMING, ANIME, DOWNLOAD }

data class ServerSpec(
    val id: String,
    val name: String,
    val idType: ServerIdType = ServerIdType.TMDB,
    val supportsImdbMovie: Boolean = false,
    val supportsImdbTv: Boolean = false,
    val recordHealth: Boolean = true,
    val movieUrl: String,
    val tvUrl: String,
    val isJsonApi: Boolean = false,
    val referer: String? = null,
    val hasSubtitles: Boolean = false,
    val timeoutSec: Int = 10,
    val declaredLanguages: Set<String> = emptySet(),
    val animeOnly: Boolean = false,
    val speed: ServerSpeed = ServerSpeed.NORMAL,
    val reliable: Boolean = false,
    val downloadFriendly: Boolean = false,
    val supports4k: Boolean = false,
    val fallbackId: String? = null,
) {
    val tier: ServerTier
        get() = when {
            animeOnly -> ServerTier.ANIME
            downloadFriendly && !reliable -> ServerTier.DOWNLOAD
            else -> ServerTier.STREAMING
        }

    fun supportsImdb(type: String): Boolean =
        if (type == "movie") supportsImdbMovie else supportsImdbTv
}

object ServerFarm {

    val allServers: List<ServerSpec> = listOf(
        ServerSpec(
            id = "moviebox", name = "MovieBox",
            idType = ServerIdType.TMDB,
            movieUrl = "https://h5-api.aoneroom.com/wefeed-h5api-bff/app/get-latest-app-pkgs?app_name=moviebox",
            tvUrl = "https://h5-api.aoneroom.com/wefeed-h5api-bff/app/get-latest-app-pkgs?app_name=moviebox",
            isJsonApi = true, referer = "https://movieboxonline.net/",
            hasSubtitles = true, timeoutSec = 65,
            speed = ServerSpeed.FAST, reliable = true, downloadFriendly = true,
            supports4k = true,
        ),
        ServerSpec(
            id = "vidbolt", name = "VidBolt",
            idType = ServerIdType.TMDB,
            movieUrl = "https://vidbolt.xyz/api/resolve?type=movie&id={id}",
            tvUrl = "https://vidbolt.xyz/api/resolve?type=tv&id={id}&season={season}&episode={episode}",
            isJsonApi = true, referer = "https://vidbolt.xyz/",
            hasSubtitles = true, timeoutSec = 25,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "vidy", name = "Vidy",
            idType = ServerIdType.TMDB,
            movieUrl = "https://www.vidy.st/movie/{id}?color=DC2626",
            tvUrl = "https://www.vidy.st/tv/{id}/{season}/{episode}?color=DC2626",
            referer = "https://www.vidy.st/",
            hasSubtitles = false, timeoutSec = 40,
            supports4k = true,
        ),
        ServerSpec(
            id = "tooniboy", name = "ToonStream",
            idType = ServerIdType.TMDB,
            movieUrl = "https://tooniboy.xyz/home",
            tvUrl = "https://tooniboy.xyz/home",
            referer = "https://tooniboy.xyz/",
            hasSubtitles = false, timeoutSec = 45,
            animeOnly = true, speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "gdmirror", name = "GD Mirror",
            idType = ServerIdType.TMDB,
            supportsImdbMovie = true, supportsImdbTv = true,
            movieUrl = "https://streams.theneozen.com/embed/movie/{id}?key=e11a7debaaa4f5d25b671706ffe4d2acb56efbd4#",
            tvUrl = "https://streams.theneozen.com/embed/tv/{id}/{season}/{episode}?key=e11a7debaaa4f5d25b671706ffe4d2acb56efbd4#",
            referer = "https://streams.theneozen.com/",
            hasSubtitles = false, timeoutSec = 30,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "vidly", name = "Vidly",
            idType = ServerIdType.TMDB,
            movieUrl = "https://vidly.pro/embed/movie/{id}",
            tvUrl = "https://vidly.pro/embed/tv/{id}/{season}/{episode}",
            referer = "https://vidly.pro/",
            hasSubtitles = true, timeoutSec = 25,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "vidrift", name = "Vidrift",
            idType = ServerIdType.TMDB,
            movieUrl = "https://embed.vidrift.net/embed/movie/{id}",
            tvUrl = "https://embed.vidrift.net/embed/tv/{id}/{season}/{episode}",
            referer = "https://embed.vidrift.net/",
            hasSubtitles = true, timeoutSec = 25,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "vidlink", name = "VidLink",
            idType = ServerIdType.TMDB,
            supportsImdbMovie = true,
            movieUrl = "https://vidlink.pro/api/b/movie/{id}?multiLang=1",
            tvUrl = "https://vidlink.pro/api/b/tv/{id}/{season}/{episode}?multiLang=1",
            isJsonApi = true, referer = "https://vidlink.pro/",
            hasSubtitles = true, timeoutSec = 25,
            declaredLanguages = emptySet(),
            speed = ServerSpeed.VERY_FAST,
        ),
        ServerSpec(
            id = "netmirror", name = "NetMirror",
            idType = ServerIdType.TMDB,
            movieUrl = "https://net78.cc/api/embed-tmdb/{id}?type=movie",
            tvUrl = "https://net78.cc/api/embed-tmdb/{id}?type=tv&se={season}&ep={episode}",
            isJsonApi = true, referer = "https://net78.cc/",
            hasSubtitles = true, timeoutSec = 50,
            declaredLanguages = emptySet(),
            speed = ServerSpeed.FAST, reliable = true, downloadFriendly = true,
        ),
        ServerSpec(
            id = "atlantic", name = "Atlantic",
            idType = ServerIdType.TMDB,
            movieUrl = "https://stream.hls.lol/mbox?tmdbId={id}&type=movie",
            tvUrl = "https://stream.hls.lol/mbox?tmdbId={id}&type=tv&seasonId={season}&episodeId={episode}",
            isJsonApi = true, referer = "https://atlantic.bz/",
            hasSubtitles = false, timeoutSec = 20,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "bingr", name = "Bingr",
            idType = ServerIdType.TMDB,
            movieUrl = "https://bingr.st/watch/movie/{id}",
            tvUrl = "https://bingr.st/watch/tv/{id}/{season}/{episode}",
            referer = "https://bingr.st/",
            hasSubtitles = true, timeoutSec = 20,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "vumeto", name = "Vumeto",
            idType = ServerIdType.TMDB,
            movieUrl = "https://player.vumeto.live/embed/movie/{id}",
            tvUrl = "https://player.vumeto.live/embed/tv/{id}/{season}/{episode}",
            referer = "https://vumeto.live/",
            hasSubtitles = true, timeoutSec = 30,
            speed = ServerSpeed.FAST, supports4k = true,
        ),
        ServerSpec(
            id = "bikiniflix", name = "BikiniFlix",
            idType = ServerIdType.TMDB,
            movieUrl = "https://media.bikiniflix.xyz/source1/movie/{id}?format=png&title={id}",
            tvUrl = "https://media.bikiniflix.xyz/source1/tv/{id}/{season}/{episode}?format=png&title={id}",
            referer = "https://bikiniflix.xyz/",
            hasSubtitles = true, timeoutSec = 25,
            speed = ServerSpeed.FAST, supports4k = true,
        ),
        ServerSpec(
            id = "cno", name = "Cno",
            idType = ServerIdType.TMDB,
            movieUrl = "https://beta.cno.to/screen/master/movie/{id}",
            tvUrl = "https://beta.cno.to/screen/master/tv/{id}/{season}/{episode}",
            referer = "https://beta.cno.to/",
            hasSubtitles = false, timeoutSec = 20,
            speed = ServerSpeed.FAST, supports4k = true,
        ),
        ServerSpec(
            id = "play4u", name = "Play4u",
            idType = ServerIdType.IMDB,
            movieUrl = "https://play4u.org/watch/{id}",
            tvUrl = "https://play4u.org/series/{id}/s-{season}/ep-{episode}",
            referer = "https://play4u.org/",
            hasSubtitles = true, timeoutSec = 25,
            speed = ServerSpeed.NORMAL,
            reliable = false,
        ),
        ServerSpec(
            id = "meowtv", name = "MeowTV",
            idType = ServerIdType.TMDB,
            supportsImdbMovie = true, supportsImdbTv = true,
            movieUrl = "https://api.meowtv.ru/streams/movie/{id}?s=acme&list=1",
            tvUrl = "https://api.meowtv.ru/streams/tv/{id}/{season}/{episode}?s=acme&list=1",
            isJsonApi = true, referer = "https://meowtv.ru/",
            hasSubtitles = true, timeoutSec = 25,
            speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "multimovies", name = "MultiMovies",
            idType = ServerIdType.TMDB,
            movieUrl = "https://m1.multimovies.courses/search?q={id}",
            tvUrl = "https://m1.multimovies.courses/search?q={id}",
            referer = "https://m1.multimovies.courses/",
            hasSubtitles = true, timeoutSec = 45,
            speed = ServerSpeed.NORMAL, downloadFriendly = true,
            supports4k = true, fallbackId = "vidrift",
        ),
        ServerSpec(
            id = "4khdhub", name = "4KHDHub",
            idType = ServerIdType.TMDB,
            movieUrl = "https://4khdhub.one/?s={id}",
            tvUrl = "https://4khdhub.one/?s={id}",
            referer = "https://4khdhub.one/",
            hasSubtitles = false, timeoutSec = 70,
            speed = ServerSpeed.SLOW, downloadFriendly = true,
            supports4k = true, fallbackId = "hdhub4u",
        ),
        ServerSpec(
            id = "bollyflix", name = "Bollyflix",
            idType = ServerIdType.TMDB,
            movieUrl = "https://new1.bollyflix.tours/search/{id}/page/1/",
            tvUrl = "https://new1.bollyflix.tours/search/{id}/page/1/",
            referer = "https://new1.bollyflix.tours/",
            hasSubtitles = false, timeoutSec = 60,
            speed = ServerSpeed.SLOW, downloadFriendly = true,
            supports4k = true, fallbackId = "multimovies",
        ),
        ServerSpec(
            id = "vegamovies", name = "VegaMovies",
            idType = ServerIdType.TMDB,
            movieUrl = "https://vegamovies.latino/",
            tvUrl = "https://vegamovies.latino/",
            referer = "https://vegamovies.latino/",
            hasSubtitles = false, timeoutSec = 60,
            declaredLanguages = setOf("Hindi", "Tamil", "Telugu"),
            speed = ServerSpeed.SLOW, downloadFriendly = true,
            supports4k = true, fallbackId = "hindmoviez",
        ),
        ServerSpec(
            id = "hindmoviez", name = "HindMoviez",
            idType = ServerIdType.TMDB,
            movieUrl = "https://hindmovie.one/",
            tvUrl = "https://hindmovie.one/",
            referer = "https://hindmovie.one/",
            hasSubtitles = false, timeoutSec = 60,
            speed = ServerSpeed.SLOW, downloadFriendly = true, fallbackId = "moviesdrive",
        ),
        ServerSpec(
            id = "hdhub4u", name = "HDHub4u",
            idType = ServerIdType.TMDB,
            movieUrl = "https://new8.hdhub4u.cl/",
            tvUrl = "https://new8.hdhub4u.cl/",
            referer = "https://new8.hdhub4u.cl/",
            hasSubtitles = false, timeoutSec = 60,
            speed = ServerSpeed.SLOW, downloadFriendly = true,
            supports4k = true, fallbackId = "moviesdrive",
        ),
        ServerSpec(
            id = "moviesdrive", name = "MoviesDrive",
            idType = ServerIdType.TMDB,
            movieUrl = "https://new3.moviesdrive.beer/",
            tvUrl = "https://new3.moviesdrive.beer/",
            referer = "https://new3.moviesdrive.beer/",
            hasSubtitles = false, timeoutSec = 60,
            speed = ServerSpeed.SLOW, downloadFriendly = true,
        ),
        ServerSpec(
            id = "7movies", name = "7Movies",
            idType = ServerIdType.TMDB,
            movieUrl = "https://7movies.ws/api/downloads?type=movie&id={id}",
            tvUrl = "https://7movies.ws/api/downloads?type=tv&id={id}&season={season}&episode={episode}",
            referer = "https://7movies.ws/",
            hasSubtitles = false, timeoutSec = 25,
            speed = ServerSpeed.FAST, downloadFriendly = true,
            supports4k = true,
        ),
        ServerSpec(
            id = "animeworld", name = "AnimeWorld",
            idType = ServerIdType.TMDB,
            movieUrl = "https://animesalt.cx/?s={id}",
            tvUrl = "https://animesalt.cx/?s={id}",
            referer = "https://animesalt.cx/",
            hasSubtitles = false, timeoutSec = 45,
            declaredLanguages = setOf("Hindi", "Tamil", "Telugu", "Malayalam", "Bengali", "English", "Japanese"),
            animeOnly = true,
        ),
        ServerSpec(
            id = "animedekho", name = "AnimeDekho",
            idType = ServerIdType.TMDB,
            movieUrl = "https://animedekho.tv/browse/?q={id}",
            tvUrl = "https://animedekho.tv/browse/?q={id}",
            referer = "https://animedekho.tv/",
            hasSubtitles = false, timeoutSec = 45,
            declaredLanguages = setOf("Hindi", "Tamil", "Telugu", "English", "Japanese"),
            animeOnly = true, speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "netnaija", name = "NetNaija",
            idType = ServerIdType.TMDB,
            movieUrl = "https://netnaija.film/",
            tvUrl = "https://netnaija.film/",
            isJsonApi = true, referer = "https://netnaija.film/",
            hasSubtitles = false, timeoutSec = 45,
            speed = ServerSpeed.FAST, reliable = true, downloadFriendly = true,
            supports4k = true,
        ),
        ServerSpec(
            id = "toonix", name = "Toonix",
            idType = ServerIdType.TMDB,
            movieUrl = "https://toonix.bond/",
            tvUrl = "https://toonix.bond/",
            referer = "https://toonix.bond/",
            hasSubtitles = false, timeoutSec = 45,
            animeOnly = true, speed = ServerSpeed.FAST,
        ),
        ServerSpec(
            id = "multinime", name = "MultiNime",
            idType = ServerIdType.TMDB,
            movieUrl = "https://multinime.site/",
            tvUrl = "https://multinime.site/",
            referer = "https://multinime.site/",
            hasSubtitles = true, timeoutSec = 60,
            declaredLanguages = setOf("Japanese", "English"),
            animeOnly = true, speed = ServerSpeed.FAST,
            reliable = true, supports4k = true,
        ),
        ServerSpec(
            id = "hianime", name = "HiAnime",
            idType = ServerIdType.TMDB,
            movieUrl = "https://hianime.at/search?keyword={id}",
            tvUrl = "https://hianime.at/search?keyword={id}",
            referer = "https://hianime.at/",
            hasSubtitles = false, timeoutSec = 45,
            animeOnly = true,
        ),
    )

    fun buildMovieUrl(spec: ServerSpec, id: String): String =
        spec.movieUrl.replace("{id}", id)

    fun buildTvUrl(spec: ServerSpec, id: String, season: Int, episode: Int): String =
        spec.tvUrl
            .replace("{id}", id)
            .replace("{season}", season.toString())
            .replace("{episode}", episode.toString())
}

object HealthMonitor {

    private data class ServerHealth(
        val failCount: Int = 0,
        val trippedUntil: Long = 0L,
    )

    private val healthMap = java.util.concurrent.ConcurrentHashMap<String, ServerHealth>()
    private val lock = Any()

    private const val MAX_CONSECUTIVE_FAILURES = 5
    private const val TRIP_DURATION_MS = 5 * 60 * 1000L

    fun recordSuccess(serverId: String) {
        synchronized(lock) {
            val h = healthMap[serverId] ?: ServerHealth()
            healthMap[serverId] = h.copy(failCount = 0)
        }
    }

    fun recordFailure(serverId: String) {
        synchronized(lock) {
            val h = healthMap[serverId] ?: ServerHealth()
            val newFailCount = h.failCount + 1
            healthMap[serverId] = h.copy(
                failCount = newFailCount,
                trippedUntil = if (newFailCount >= MAX_CONSECUTIVE_FAILURES)
                    System.currentTimeMillis() + TRIP_DURATION_MS
                else h.trippedUntil,
            )
        }
    }

    fun isHealthy(serverId: String): Boolean {
        synchronized(lock) {
            val h = healthMap[serverId] ?: return true
            if (h.failCount >= MAX_CONSECUTIVE_FAILURES) {
                if (System.currentTimeMillis() < h.trippedUntil) return false
                healthMap[serverId] = h.copy(failCount = 0)
            }
            return true
        }
    }

    fun resetTrips() {
        synchronized(lock) {
            healthMap.replaceAll { _, h -> h.copy(failCount = 0, trippedUntil = 0L) }
        }
    }
}
