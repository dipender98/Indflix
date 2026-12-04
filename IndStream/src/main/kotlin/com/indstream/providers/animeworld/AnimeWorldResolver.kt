package com.indstream.providers.animeworld

import com.indstream.util.AnimeKit
import com.indstream.shared.RawStream

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object AnimeWorldResolver : ProviderResolver {

    override val id = "animeworld"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "animeworld multi-audio hls"
    override val missMessage = "animeworld returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        AnimeKit.resolveAnimeWorld(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
