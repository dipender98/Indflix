package com.indstream.resolvers

import com.indstream.RawStream
import com.indstream.ServerIdType
import com.indstream.ServerSpec

/**
 * Everything a resolver needs to answer a request. `id`, `embedUrl` and `referer`
 * are derived exactly as StreamEngine.resolveOne derives them today.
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
 * A provider resolver. The dispatch contract mirrors the historical if-chain in
 * StreamEngine.resolveOne: an empty result becomes an okServer/failServer pair with
 * [stageLabel]/[missMessage]/[missIsClean]; [needsEpisodeGuard] handles the tv-without-
 * season/episode skip; throwing [com.indstream.CleanMissException] propagates as a soft miss.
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
        register(Hub4kResolver)
        register(FslResolver)
        register(LinkIndexResolver)
        register(RotatorResolver)
        register(RecoverResolver)
        register(ApiDownloadsResolver)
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
