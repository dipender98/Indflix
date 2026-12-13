package com.indstream.providers

import com.indstream.shared.RawStream
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpec
import com.indstream.providers.bollyflix.BollyflixResolver
import com.indstream.providers.fourkhdhub.FourKHDHubResolver
import com.indstream.providers.vegamovies.VegamoviesResolver
import com.indstream.providers.hdhub4u.HDHub4uResolver
import com.indstream.providers.multimovies.MultiMoviesResolver
import com.indstream.providers.hindmoviez.HindMoviezResolver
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
import com.indstream.providers.bingr.BingrResolver
import com.indstream.providers.vumeto.VumetoResolver
import com.indstream.providers.play4u.Play4uResolver
import com.indstream.providers.bikiniflix.BikiniflixResolver
import com.indstream.providers.cno.CnoResolver
import com.indstream.providers.meowtv.MeowTvResolver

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
        register(VegamoviesResolver)
        register(HindMoviezResolver)
        register(HDHub4uResolver)
        register(MoviesDriveResolver)
        register(SevenMoviesResolver)
        register(BollyflixResolver)
        register(MultiMoviesResolver)
        register(AddonResolver)
        register(MultiNimeResolver)
        register(NetNaijaResolver)
        register(ToonixResolver)
        register(TooniboyResolver)
        register(BingrResolver)
        register(VumetoResolver)
        register(Play4uResolver)
        register(BikiniflixResolver)
        register(CnoResolver)
        register(MeowTvResolver)
    }

    fun register(resolver: ProviderResolver) {
        byId[resolver.id] = resolver
    }

    operator fun get(id: String): ProviderResolver? = byId[id]
}
