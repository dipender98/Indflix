package com.indstream.resolvers

import com.indstream.kit.AnimeKit
import com.indstream.RawStream

object AnimeWorldResolver : ProviderResolver {

    override val id = "animeworld"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "animeworld multi-audio hls"
    override val missMessage = "animeworld returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        AnimeKit.resolveAnimeWorld(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
