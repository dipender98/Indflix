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


Common blocks are a Cloudflare/Turnstile challenge, a 403 or 404 without the
right `Referer`/`User-Agent`, expiring signed URLs, IP binding, ad-gated links
and DRM. The plugin handles the fixable cases by forwarding the expected
headers, retrying alternate id types, trying a fallback provider, skipping
challenge pages and routing manifests and ranges through the local bridge. It
does not bypass DRM or CAPTCHA gates; those links are treated as a clean miss.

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

