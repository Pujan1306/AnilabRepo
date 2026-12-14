# Anilab Cloudstream Extension

Cloudstream 3 provider for [Anilab](https://anilab2.org), with the full catalogue,
separate SUB and DUB episodes, and a populated home page.

## Install

In Cloudstream, open **Settings → Extensions → Add repository** and paste:

```
https://raw.githubusercontent.com/Pujan1306/AnilabRepo/builds/plugins.json
```

Then install **AnilabProvider** and enable the provider.

You can also download `AnilabProvider.cs3` from the `builds` branch and use
**Install from storage**.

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
