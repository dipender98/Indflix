package com.indstream.resolvers

import com.indstream.kit.AnimeKit
import com.indstream.RawStream

object HiAnimeResolver : ProviderResolver {

    override val id = "hianime"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "hianime player config"
    override val missMessage = "hianime returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        AnimeKit.resolveHiAnime(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
