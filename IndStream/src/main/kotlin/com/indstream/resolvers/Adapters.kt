package com.indstream.resolvers

import com.indstream.CleanMissException
import com.indstream.MultiNime
import com.indstream.NetNaija
import com.indstream.RawStream
import com.indstream.StremioNuvioAddons
import com.indstream.TmdbService
import com.indstream.Tooniboy
import com.indstream.Toonix
import com.indstream.kit.Reporting

object AddonResolver : ProviderResolver {
    override val id = StremioNuvioAddons.SERVER_ID
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "addon manifests"
    override val missMessage = "addons returned no playable streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val addonId = ctx.imdbId?.trim()?.takeIf { it.startsWith("tt") }
        if (addonId == null) {
            Reporting.failServer(ctx.spec, "IMDB id unavailable for addon lookup (soft miss, no breaker trip)", isCleanMiss = true)
            return emptyList()
        }
        return StremioNuvioAddons.resolve(addonId, ctx.type, ctx.season, ctx.episode)
    }
}

object MultiNimeResolver : ProviderResolver {
    override val id = "multinime"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "multinime flixcloud"
    override val missMessage = "multinime returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        MultiNime.resolve(ctx.tmdbId, ctx.type, ctx.season, ctx.episode, ctx.spec.name)
}

object NetNaijaResolver : ProviderResolver {
    override val id = "netnaija"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "netnaija api"
    override val missMessage = "netnaija returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        NetNaija.resolve(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object ToonixResolver : ProviderResolver {
    override val id = "toonix"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "toonix payload"
    override val missMessage = "toonix returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val title = TmdbService.fetchMeta(ctx.tmdbId, ctx.type)?.name
            ?: throw CleanMissException("no title for tmdb=${ctx.tmdbId} (title-keyed API)")
        return Toonix.resolve(ctx.spec, title, ctx.type, ctx.season, ctx.episode)
    }
}

object TooniboyResolver : ProviderResolver {
    override val id = "tooniboy"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "tooniboy mirrors hls"
    override val missMessage = "tooniboy returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        Tooniboy.resolve(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
