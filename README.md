## About

Indflix is a [CloudStream](https://github.com/recloudstream/cloudstream)
provider plugin for movies, TV series, anime, and cartoons. It races
multiple independent stream servers per title and exposes
**multi-language audio** — Hindi, English, Tamil, Telugu, dubbed, dual-audio.

New to CloudStream? Start with the [CloudStream Wiki](https://cloudstream.miraheze.org).

## Join the Telegram Group
(https://t.me/+zWzCcoj9q143NTBl).

## Install

CloudStream → **Settings** → **Extensions** → **Add repository**:

```
https://raw.githubusercontent.com/dipender98/Indflix/builds/repo.json
```

## Features

- 🌐 **Multi-language audio** — Hindi, English, Tamil, Telugu, Kannada,
  Malayalam, Bengali, dual-audio; each stream is labelled with its
  actual audio language
- 📺 **Full media support** — Movies, TV series, anime, anime movies,
  cartoons, plus NetNaija, Toonix, Bollyflix and MultiMovies sources
- 🎯 **Quality gate** — streams below 720p filtered out; up to 4K
- ⚙️ **8-worker scheduler** — 4 streaming, 2 anime-only and 2 low-priority download workers
- 🖼️ **Poster setting** — toggle BetterPosters on/off under Settings → Posters
- 🎨 **Artwork** — BetterPosters artwork when available, TMDB title logos and
  YouTube trailers in the detail screen
- 🧩 **Extra sources** — NetNaija, Toonix, Bollyflix and MultiMovies sit alongside the existing server farm
- 🔁 **Provider fallbacks** — file-index providers hand off to a second provider when they miss
- 🌉 **Local bridge** — loopback HLS/DASH proxy rewrites manifests and forwards player headers

## How it works

CloudStream calls the plugin through `MainAPI`:

1. `search()` and `getMainPage()` return cards. Cards carry a TMDB or IMDb URL,
   not a provider URL.
2. `load()` converts that URL into a movie or TV `LoadResponse`, including
   artwork, cast, seasons and episodes.
3. `loadLinks()` sends the TMDB/IMDb id to `StreamEngine`. A `ServerFarm` entry
   supplies the provider's search URL, timeout, id type and flags.
4. Each resolver returns `RawStream` values. Generic providers use the shared
   file-host parser; providers with special markup get a dedicated resolver.
5. `emit()` probes manifests, reads real height and audio languages, drops
   anything below 720p, wraps adaptive manifests through a local proxy, and
   hands `ExtractorLink` objects to CloudStream's player.

The main moving parts are:

| File | Role |
| --- | --- |
| `IndStreamPlugin.kt` | `MainAPI`, search, home rows, detail pages, `loadLinks` |
| `ServerRegistry.kt` | provider list and per-provider settings |
| `StreamEngine.kt` | resolution, fallback, validation, link emission |
| `LinkNaming.kt` | quality, language and display-name rules |
| `ManifestLanguageProxy.kt` | local HLS audio-variant proxy |
| `LocalStreamBridge.kt` | loopback HLS/DASH range proxy and manifest rewriter |
| `Settings.kt` / `SettingsUi.kt` | persisted options and settings sheet |

### When a provider blocks

Common blocks are a Cloudflare/Turnstile challenge, a 403 or 404 without the
right `Referer`/`User-Agent`, expiring signed URLs, IP binding, ad-gated links
and DRM. The plugin handles the fixable cases by forwarding the expected
headers, retrying alternate id types, trying a fallback provider, skipping
challenge pages and routing manifests and ranges through the local bridge. It
does not bypass DRM or CAPTCHA gates; those links are treated as a clean miss.

### Adding a provider

1. Add a `ServerSpec` to `ServerFarm.allServers` with its id, name, id type,
   URL templates, timeout and flags.
2. Try the generic path first. If it needs custom parsing, add a dispatch in
   `StreamEngine.resolveOne()` and a resolver that returns `RawStream`.
3. Reuse `titleYear`, `headingAnchorHits`, `fileHostLinks`,
   `episodeOrSeason`, `hostStreams` and `firstSuccessParallel` before writing
   new parsing code.
4. Keep the 720p floor, resolve audio only from real evidence, add a live test,
   and remove any stale entry from `RejectedServers.kt`.
5. Run `gradlew :IndStream:test :IndStream:make`.

## License

[GPL-3.0](LICENSE) · [Third-party notices](NOTICE)

## DMCA

This is a **provider plugin** for the open-source
[CloudStream](https://github.com/recloudstream/cloudstream) app.
It does **not** host, upload, or redistribute any copyrighted media.
All stream URLs are resolved at runtime from third-party APIs
independent of this project.

These extensions function like an ordinary browser that fetches
video files from the internet. The content accessed is not hosted
by this repository or the CloudStream app. It is the sole
responsibility of the user to comply with their country's or
state's laws. If you believe content is violating intellectual
property, please contact the actual file hosts — not the owners
of this repository.

If you are a copyright holder and believe that **source code** in
this repository infringes your copyright, open an
[issue](https://github.com/dipender98/Indflix/issues).

## Credits

- [CloudStream](https://github.com/recloudstream/cloudstream) · [recloudstream](https://github.com/recloudstream)
- [CSX CineStream](https://github.com/SaurabhKaperwan/CSX) · [CSX Utils](https://github.com/SaurabhKaperwan/Utils)
- [CloudstreamExtensions](https://github.com/CloudstreamExtensions)
- [enc-dec.app](https://enc-dec.app) decryption endpoints

