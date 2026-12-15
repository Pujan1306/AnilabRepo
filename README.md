# Anilab Cloudstream Extension

Cloudstream 3 provider for [Anilab](https://anilab2.org), with the full catalogue,
separate SUB and DUB episodes, smart recommendations and a populated home page.

## Install

In Cloudstream, open **Settings → Extensions → Add repository** and paste:

```
https://raw.githubusercontent.com/Pujan1306/AnilabRepo/main/repo.json
```

Then install **AnilabProvider** and enable the provider.

You can also download `AnilabProvider.cs3` from the `builds` branch and use
**Install from storage**.

## Does the repo keep watch history?

No — and it does not need to. **Cloudstream stores watch history, resume
position and watched ticks on your device**, keyed by the extension's stable
`uniqueUrl`, episode numbers and season data. The repo only contains extension
code, so your history stays private on the device and survives app restarts,
provider updates and repo reinstall. Use Cloudstream's built-in **Continue
Watching** row to resume an episode where you stopped, or use its next-episode
button to keep going until the season is finished.

## Features

- **Continue watching across restarts.** Stable post IDs (`uniqueUrl`), episode
  numbers and SUB/DUB URLs keep Cloudstream's Continue Watching, resume
  position, watched ticks and next-episode button working through updates.
- **SUB and DUB episode lists** built from the real Kyoto server list. Episodes
  carry thumbnails, descriptions, filler labels, runtime, air date and score
  when the API provides them; movies fall back to the post overview.
- **Next-season recommendations.** Season links from `/seasons` and `/post` are
  merged and ranked (sequels, next season and newer years first; prequels,
  recaps, compilations and side stories last). The best candidate is pinned as
  `Next Season · …` at the top of Recommendations, so finishing season 1 is one
  tap away from starting season 2.
- **Netflix-style recommendations** from similar, related and season data, with
  Cloudstream/AniList tracker enrichment for banners, next-airing dates and
  episode metadata. The extension leaves the background empty so AniList art
  can fill it cleanly.
- **Full home page**: every API section — Spotlight, Trending, Most Popular,
  Top Airing, Most Watched, Most Favorite, Top 10 Today, Top 10 Week and Top 10
  Month — plus Latest Episodes, locally ranked `⭐ Top Rated` and `🔥 Airing
  Now` rows, and genre rows (Action, Romance, Fantasy, Comedy, Sci-Fi).
- **Fast, persistent metadata cache.** Anilab has no bulk metadata endpoint, so
  each card normally needs its own `/post` request. The extension stores that
  JSON on disk (`anilab_cache_v3`, with sensible expiry and stale fallback),
  deduplicates concurrent requests for the same ID, runs up to 16 metadata
  fetches in parallel and serves repeat launches almost instantly.
- **Parallel details loading.** `/post`, `/episodes` and `/seasons` load
  concurrently; the season lookup has a short timeout and falls back to the
  season refs embedded in `/post`. Episode and season responses are cached
  briefly in memory so reopening a title is instant.
- **Fast link loading.** `/servers` and `/stream` results are cached briefly,
  every server is resolved concurrently, and each link plus subtitles is emitted
  the moment it is ready instead of waiting for the slowest server. Links and
  subtitles are deduplicated across servers, slow hosts time out, and Kyoto
  requests are cancellable with a wider connection pool.

## Build

Requires JDK 17 and Android SDK 35.

```bash
./gradlew :AnilabProvider:make
```

On Windows:

```powershell
.\gradlew.bat :AnilabProvider:make
```

Output: `AnilabProvider/build/AnilabProvider.cs3`

The GitHub Actions workflow builds the plugin on every push to `main` and publishes
the `.cs3` plus `plugins.json` to the `builds` branch.

## Notes

- Kyoto playback uses app version `137`. If `/episodes` returns HTTP 401, update
  `KYOTO_APP_VERSION` and `KYOTO_SEED_HEX` in `KyotoSigner.kt` and rebuild.
- JSON is parsed with Jackson's tree model, not Kotlin reflection. Keep it that way;
  D8 strips Kotlin metadata used by reflection-based DTO parsing.
- Metadata is cached in the app's private files directory (`anilab_cache_v3`).
  Clearing Cloudstream's app storage also clears this cache.
