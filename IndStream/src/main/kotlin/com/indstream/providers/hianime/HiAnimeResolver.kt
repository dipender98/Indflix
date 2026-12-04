package com.indstream.providers.hianime

import com.indstream.util.AnimeKit
import com.indstream.shared.RawStream

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object HiAnimeResolver : ProviderResolver {

    override val id = "hianime"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "hianime player config"
    override val missMessage = "hianime returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        AnimeKit.resolveHiAnime(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
