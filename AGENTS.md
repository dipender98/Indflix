# Agent Instructions

MANDATORY: Before making ANY code changes or writing ANY code, read `.roomodes` in the repository root and follow all rules in it. `.roomodes` is the canonical source of project rules for every AI agent/model (Kilo, Claude Code, Cursor, Copilot, Codex, etc.), not just Kilo. Do not rely on memory or previously seen rules — re-read `.roomodes` at the start of each session/task before editing files.

## Build / verify (IndStream)

- JDK 17 + Android SDK 36 are required: `JAVA_HOME=$HOME/jdk ANDROID_HOME=$HOME/android-sdk ./gradlew :IndStream:make`.
- Unit tests: `./gradlew :IndStream:testDebugUnitTest`. A few tests hit live provider sites (`*LiveCheckTest`) and fail when a third-party mirror rotates; assert structural facts (referer-gated mirror present), not host names.
- Publish: copy `IndStream/build/IndStream.cs3` into the `builds` branch, bump `version`, `fileSize`, `fileHash` in `plugins.json`.

## Playback invariants

- `AbyssProxy` serves a chunked remote mp4: always stream byte ranges progressively and keep `Content-Length` exact. Whole-chunk prefetch causes ~1 s seek latency and truncated bodies.
- Bridge URLs are `127.0.0.1`; never render them as a host label (`LinkNaming.hostLabel` returns "" for loopback).
- Provider resolution is time-boxed: return partial results instead of awaiting every embed (MultiMovies budget = 7 s).
- `FileHostKit.unpack` must never throw: packers use radix up to 62 and one exception aborts a whole provider run.
- AnimeDekho fan-out is capped at 6 s; return the sources that finished instead of waiting on dead mirrors.
- Emit one link per stream and let the player expose audio tracks; never split a master into per-language loopback URLs.
- `providers/modiplay/ModiplayKit.kt` is the one scraper for the modiplay download index (`/download/{slug}-s01e08`), shared by MultiMovies and GD Mirror. It maps download pages to embed pages: StreamHG `hanerix.com/f|d/{id}` to `/e/{id}`, EarnVids `minochinos|callistanise|morencius/download/{id}` to `minochinos.com/embed/{id}`; vidara/bysetayico/abstream `/e/{id}`, vsembed, todayfiles-play and filesunny-play are already playable and pass through. The placeholder hosts (multimovies.rpmhub.site, server1.uns.bio, *.p2pplay.pro, embedseek, embed4me) only serve a "system is under maintenance" page and are deliberately unmapped. Measured over 31 live pages.
- Quality dedupe is per registrable CDN domain + height + audio, not per server name: the same file arrives from two embed routes and from rotating CDN subdomains, and listing it twice is what users report as "double qualities".
- Play direct by default: the player resolves relative variant URIs and sends `link.headers` itself, which is what StreamHG/EarnVids style CDNs need. Only a master whose audio groups declare no usable `LANGUAGE` goes through `ManifestLanguageProxy.urlFor(master, url)` (it has no track for the player to select). `needsLanguageRewrite` is the single switch for that, and it is also the buffering fix: the loopback hop only exists where it is required.
- Do not force `requiresBridge = true` on Toonix: its worker mp4s return an empty body through the local bridge. Bridge only HLS there.
- ffprobe cannot reach several CDNs (acek-cdn, premilkyway, fcxmb, ravok, instadl) that the plugin's own OkHttp layer fetches fine, so a probe failure is not proof of a plugin bug. Verify a link by fetching it with the plugin's client first.
- MultiMovies lists its servers as `button[data-url]` chips, not iframes. Read the chips, and keep `MULTIMOVIES_EMBED_RE` current: an unknown host is silently dropped, so a rotated embed domain looks like "the source is missing" rather than a failure.
- GD Mirror rotates its front domain (`streams.iqsmartgames.com` went NXDOMAIN, now `streams.theneozen.com`). Try `GdMirrorVars.EMBED_HOSTS` in order and take `api_url`/`player_base` from the embed page; never assume the hardcoded host answers.
- GD Mirror's own stream page can hand out an ad-only variant playlist (hundreds of tiktokcdn image segments). Filter ad segments before probing, and treat a candidate whose first real segment 404s as dead instead of trusting the master.
