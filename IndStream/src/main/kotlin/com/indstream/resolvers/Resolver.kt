package com.indstream.resolvers

import com.indstream.RawStream
import com.indstream.ServerIdType
import com.indstream.ServerSpec
import com.indstream.resolvers.gateway.BollyflixResolver
import com.indstream.resolvers.gateway.FourKHDHubResolver
import com.indstream.resolvers.gateway.FslResolver
import com.indstream.resolvers.gateway.HDHub4uResolver
import com.indstream.resolvers.gateway.Movies4uResolver
import com.indstream.resolvers.gateway.MultiMoviesResolver
import com.indstream.resolvers.gateway.HindMoviezResolver
import com.indstream.resolvers.gateway.MoviesDriveResolver
import com.indstream.resolvers.gateway.SevenMoviesResolver

/**
 * Everything a resolver needs to answer a request.
 */
data class ResolveContext(
    val spec: ServerSpec,
    val tmdbId: Int,
    val imdbId: String?,
    val type: String,
    val season: Int,
    val episode: Int,
    val keyType: ServerIdType,
    val id: String,
    val embedUrl: String,
    val referer: String,
)

/**
 * A provider resolver. An empty result is reported as a miss using
 * [stageLabel]/[missMessage]/[missIsClean]; [needsEpisodeGuard] skips tv requests
 * without season/episode; throwing [com.indstream.CleanMissException] is a soft miss.
 */
interface ProviderResolver {
    val id: String
    val needsEpisodeGuard: Boolean
    val missIsClean: Boolean
    val stageLabel: String
    val missMessage: String
    suspend fun resolve(ctx: ResolveContext): List<RawStream>
}

object ResolverRegistry {

    private val byId = HashMap<String, ProviderResolver>()

    init {
        register(VidlyResolver)
        register(VidyResolver)
        register(MovyResolver)
        register(VidBoltResolver)
        register(GdMirrorResolver)
        register(BingrResolver)
        register(VidriftResolver)
        register(AtlanticResolver)
        register(CineverseResolver)
        register(VidLinkResolver)
        register(NetMirrorResolver)
        register(AnimeWorldResolver)
        register(HiAnimeResolver)
        register(MovieBoxResolver)
        register(FourKHDHubResolver)
        register(FslResolver)
        register(HindMoviezResolver)
        register(HDHub4uResolver)
        register(MoviesDriveResolver)
        register(SevenMoviesResolver)
        register(Movies4uResolver)
        register(BollyflixResolver)
        register(MultiMoviesResolver)
        register(AddonResolver)
        register(MultiNimeResolver)
        register(NetNaijaResolver)
        register(ToonixResolver)
        register(TooniboyResolver)
    }

    fun register(resolver: ProviderResolver) {
        byId[resolver.id] = resolver
    }

    operator fun get(id: String): ProviderResolver? = byId[id]
}
