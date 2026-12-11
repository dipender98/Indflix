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
