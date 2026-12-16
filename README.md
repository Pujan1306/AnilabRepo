# Anilab & Donghua Land Cloudstream Extensions

Cloudstream 3 providers for [Anilab](https://anilab2.org) and
[Donghua Land](https://donghualand.com):

- **Anilab** — full catalogue, separate SUB and DUB episodes, smart
  recommendations and a populated home page.
- **Donghua Land** — complete 3D donghua catalogue with a Netflix-style home
  page, next-season picks and fast, subtitle-ready links.

## Install

In Cloudstream, open **Settings → Extensions → Add repository** and paste:

```
https://raw.githubusercontent.com/Pujan1306/AnilabRepo/main/repo.json
```

Then install **AnilabProvider** and/or **DonghuaLandProvider** and enable the
providers you want.

You can also download `AnilabProvider.cs3` or `DonghuaLandProvider.cs3` from
the `builds` branch and use **Install from storage**.

## Install the DubbingV3 engine from inside Cloudstream

Both extensions ship a **DubbingV3 engine** settings dialog (settings icon
next to the plugin in **Settings → Extensions**). It shows the installed engine
version and live bridge health and can download, verify and install the engine
APK, then let DubbingV3 set up its model packs and start the bridge:

1. Tap the settings icon on **AnilabProvider** (v5) or **DonghuaLandProvider**
   (v4).
2. Tap **Download & install engine (135.4 MB)** → **Download**. The extension
   downloads the pinned engine release `dubbingv3-v0.2.0` asset
   `dubbingv3-0.2.0.apk` (**135,360,249 bytes**, SHA-256
   `a3b3e139731b57ceac217a0b670cecd2877943688f88691182315004bcffa840`) from
   `https://github.com/Pujan1306/AnilabRepo/releases/download/dubbingv3-v0.2.0/dubbingv3-0.2.0.apk`
   into Cloudstream's cache. The exact size and SHA-256 are verified before
   Android's installer is opened, and a previously verified cached copy is
   reused without re-downloading.
3. If Android has not allowed installs from Cloudstream yet, tap **Open
   settings**, enable **Allow from this source**, then return to Cloudstream and
   install again. Android's package installer asks to install or update
   **DubbingV3**.
4. Back in the dialog, tap **Set up packs & start bridge**. DubbingV3 opens
   with its own confirmation, downloads any missing model packs (SHA-256
   verified, sequentially, keeping a 128 MB storage reserve) and starts the
   localhost bridge. Wait for **DubbingV3 is ready**.

- **Anilab packs (530.6 MB):** `kokoro-82m-litert-cpu` (294.8 MB) +
  `opus-mt-ja-en` (235.8 MB).
- **Donghua Land packs (543.9 MB):** `kokoro-82m-litert-cpu` (294.8 MB) +
  `opus-mt-zh-en` (249.1 MB).
- Other dialog actions: **Model packs & bridge settings** opens DubbingV3's
  Models screen, **Open DubbingV3** opens the app, and **Open release page
  (manual install)** is the fallback.
- The engine app downloads its own packs after the deep link because Android
  11+ does not allow the extension to write into DubbingV3's external files
  directory. No model weights are bundled in the `.cs3` or the APK.
- The APK is debug-signed for sideloading (minSdk 28, targetSdk 35,
  `arm64-v8a` + `x86_64`), not a Play Store release. A device with an existing
  DubbingV3 signed by a different key needs that app uninstalled first.
- The pinned engine constants live in `EngineSetup.kt` in both provider
  modules; a future engine version must update both copies and upload the
  matching GitHub release asset.

Verified on an x86_64 Android 15 (API 35) emulator with Cloudstream
4.7.0-PRE: local plugin load, dialog engine/bridge status, unknown-sources
prompt, update and fresh install through Cloudstream's FileProvider,
cached-APK reuse, single/sequential/fresh pack downloads from the setup deep
link, and bridge `/v1/health` HTTP 200. Not yet verified: real playback of the
attached AI audio track inside a player on a phone/TV, an Android bridge job
driven end-to-end by the extension, and ARM64/TV hardware.

## AI Dub via DubbingV3 (optional, local bridge)

Both providers can attach an AI-generated dub to the original links as an
extra audio track when the free **DubbingV3** companion is running on the same
device (Android/TV app) or on your PC (`python -m dubbingv3 serve`):

1. Start the bridge: use the extension dialog's **Set up packs & start bridge**
   (see above), open the DubbingV3 app and tap **Start Cloudstream bridge**, or
   run `python -m dubbingv3 serve` on the PC. All listen on
   `http://127.0.0.1:47653`.
2. Open an episode in Cloudstream and pick a stream link.
3. The extension submits a deterministic job for that episode
   (`provider + series + episode + languages`). On the first open, original
   links play immediately while the bridge translates (beam search + quality
   gate) and synthesizes speech in the background.
4. Open the episode's links again once the job is ready (or immediately if it
   was already cached). Links now carry a second audio track labelled with the
   target language (`eng` / `hin` ISO 639-2), plus the translated subtitle when
   the source subtitle was Japanese or Chinese. The original video and original
   audio are untouched.

- **Source subtitles**: Japanese preferred on Anilab, Chinese preferred on
  Donghua Land; when only English subtitles exist the bridge reads the official
  English subtitle as an `en -> en` dub. Target is English by default.
- **Original audio fallback**: any cue rejected by the quality gate or failed
  during synthesis is left out of the translated subtitle and dub; the PC
  bridge mixes untouched original audio into those windows of the M4A. The
  Android bridge exports a dub-only M4A and keeps the original stream as a
  separate Cloudstream audio track.
- **Graceful failure**: if the bridge is offline, returns an error, times out,
  or the Cloudstream build lacks `ExtractorLink.audioTracks`, the providers
  emit exactly the original links and subtitles and never fail the episode.
- **Jobs**: `POST /v1/jobs`, `GET /v1/jobs/<id>`, `GET /v1/health`,
  `GET /v1/jobs/<id>/audio.m4a`, `GET /v1/jobs/<id>/translated.srt` (Range
  supported). Results persist under the bridge data directory. Set
  `DubBridge.TOKEN` in both `DubBridge.kt` files if you run the PC bridge with
  `--token`.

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

## Donghua Land

Donghua Land is a separate provider (`DonghuaLandProvider.cs3`) that talks to
the app's public catalogue API (`api.animevio.com`), never the admin endpoints.

- **Whole catalogue, no account required.** 88 visible shows and ~1,700
  episodes are read from `catalog.php` / `episodes.php`. The app's Firestore,
  billing, ad and update gates are ignored because the public endpoints already
  expose every embed.
- **Netflix-style home.** Spotlight hero (featured shows), `🔥 Trending Now`,
  `🆕 New Episodes`, `▶ Ongoing`, plus `⭐ Top Rated` and genre rows — all
  ranked locally from catalogue metrics, so the first screen is full even
  before you scroll.
- **Next-season recommendations.** Season numbers are parsed from titles
  (`Jade Dynasty S1`, `The Great Ruler S1 - S2`, …), franchises are grouped and
  `Next Season · …` is pinned first, followed by the other seasons and similar
  shows. Verified across all 88 shows.
- **Stable history and resume.** `uniqueUrl` is the show slug and episode URLs
  are `${show.id}|${episodeNumber}`, so Continue Watching, resume position and
  watched ticks survive restarts and provider updates.
- **Fast links with subtitles.** Dailymotion is resolved through the public
  player metadata (HLS + subtitle tracks, `Referer: geo.dailymotion.com`),
  Linkshorty/9animez qualities are parsed from the inline page JSON
  (`Referer: cdn.9animez.to`), and Odysee is best-effort (`contentUrl`). Links
  and subtitles are emitted as each server resolves, deduplicated by URL, with
  a 35 s per-server timeout.
- **Disk cache with stale fallback.** The catalogue is cached for 30 minutes
  and each show's episodes for 3 hours in `donghualand_cache_v1`, so repeat
  launches and re-opens are near-instant and still work if the API hiccups.

## Build

Requires JDK 17 and Android SDK 35.

```bash
./gradlew :AnilabProvider:make :DonghuaLandProvider:make makePluginsJson
```

On Windows:

```powershell
.\gradlew.bat :AnilabProvider:make :DonghuaLandProvider:make makePluginsJson
```

Outputs:

- `AnilabProvider/build/AnilabProvider.cs3`
- `DonghuaLandProvider/build/DonghuaLandProvider.cs3`
- `build/plugins.json`

The GitHub Actions workflow builds both plugins on every push to `main` and
publishes the `.cs3` files plus `plugins.json` to the `builds` branch.

## Notes

- Kyoto playback uses app version `137`. If `/episodes` returns HTTP 401, update
  `KYOTO_APP_VERSION` and `KYOTO_SEED_HEX` in `KyotoSigner.kt` and rebuild.
- JSON is parsed with Jackson's tree model, not Kotlin reflection. Keep it that way;
  D8 strips Kotlin metadata used by reflection-based DTO parsing.
- Metadata is cached in the app's private files directory (`anilab_cache_v3`).
  Clearing Cloudstream's app storage also clears this cache.
- Donghua Land reads only public endpoints (`catalog.php`, `episodes.php`); the
  admin API and the app's exposed admin key are intentionally not used. Its
  cache lives in `donghualand_cache_v1` alongside the Anilab cache.
