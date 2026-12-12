package com.indstream.providers

import com.indstream.shared.RawStream
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpec
import com.indstream.providers.bollyflix.BollyflixResolver
import com.indstream.providers.fourkhdhub.FourKHDHubResolver
import com.indstream.providers.fsl.FslResolver
import com.indstream.providers.hdhub4u.HDHub4uResolver
import com.indstream.providers.multimovies.MultiMoviesResolver
import com.indstream.providers.hindmoviez.HindMoviezResolver
import com.indstream.providers.mkvbase.MkvbaseResolver
import com.indstream.providers.moviesdrive.MoviesDriveResolver
import com.indstream.providers.sevenmovies.SevenMoviesResolver

import com.indstream.providers.addon.AddonResolver
import com.indstream.providers.animeworld.AnimeWorldResolver
import com.indstream.providers.animedekho.AnimeDekhoResolver
import com.indstream.providers.atlantic.AtlanticResolver
import com.indstream.providers.gdmirror.GdMirrorResolver
import com.indstream.providers.hianime.HiAnimeResolver
import com.indstream.providers.moviebox.MovieBoxResolver
import com.indstream.providers.multinime.MultiNimeResolver
import com.indstream.providers.netmirror.NetMirrorResolver
import com.indstream.providers.netnaija.NetNaijaResolver
import com.indstream.providers.tooniboy.TooniboyResolver
import com.indstream.providers.toonix.ToonixResolver
import com.indstream.providers.vidbolt.VidBoltResolver
import com.indstream.providers.vidlink.VidLinkResolver
import com.indstream.providers.vidly.VidlyResolver
import com.indstream.providers.vidrift.VidriftResolver
import com.indstream.providers.vidy.VidyResolver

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
        register(VidBoltResolver)
        register(GdMirrorResolver)
        register(VidriftResolver)
        register(VidLinkResolver)
        register(NetMirrorResolver)
        register(AtlanticResolver)
        register(AnimeWorldResolver)
        register(AnimeDekhoResolver)
        register(HiAnimeResolver)
        register(MovieBoxResolver)
        register(FourKHDHubResolver)
        register(FslResolver)
        register(HindMoviezResolver)
        register(HDHub4uResolver)
        register(MoviesDriveResolver)
        register(MkvbaseResolver)
        register(SevenMoviesResolver)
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
