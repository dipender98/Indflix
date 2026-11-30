package com.indstream.resolvers

import com.indstream.RawStream
import com.indstream.StreamEngine

object FslResolver : ProviderResolver {
    override val id = "fsl"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "fast file links"
    override val missMessage = "fast file family returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveFsl(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object LinkIndexResolver : ProviderResolver {
    override val id = "hindmoviez"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "link index files"
    override val missMessage = "link index returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveLinkIndex(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object RotatorResolver : ProviderResolver {
    override val id = "hdhub4u"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "rotator archive files"
    override val missMessage = "rotator archive returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveRotatorFiles(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object RecoverResolver : ProviderResolver {
    override val id = "moviesdrive"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "recover search files"
    override val missMessage = "recover search returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveRecoverFiles(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object ApiDownloadsResolver : ProviderResolver {
    override val id = "7movies"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "api downloads"
    override val missMessage = "api downloads returned no files (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveApiDownloads(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object Movies4uResolver : ProviderResolver {
    override val id = "movies4u"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "movies4u lookup files"
    override val missMessage = "movies4u returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveMovies4u(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object BollyflixResolver : ProviderResolver {
    override val id = "bollyflix"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "file index"
    override val missMessage = "no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveBollyflix(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}

object MultiMoviesResolver : ProviderResolver {
    override val id = "multimovies"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "embed index"
    override val missMessage = "no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveMultimovies(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
