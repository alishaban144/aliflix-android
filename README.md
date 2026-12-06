# Aliflix

Aliflix is an Android phone app for discovering movies and series, playing and downloading supported streams, and keeping a personal library. Ask Aliflix handles recommendations. Talk supports voice conversations in Discover and with scene context in the player.

[Download the mobile APK](https://github.com/alishaban144/aliflix-android/releases/latest/download/aliflix-mobile.apk) · [Latest release notes](https://github.com/alishaban144/aliflix-android/releases/latest)

The published app requires Android 10 or later on an ARM64 phone. Build from source with JDK 17, Android SDK Platform 37, Build Tools 36.0.0 or later, and the checked-in Gradle wrapper. Android Studio can set the SDK location, or you can copy `local.properties.example` to `local.properties` and set `sdk.dir`.

```powershell
.\scripts\verify-build.ps1
```

```bash
bash gradlew :app:testMobileDebugUnitTest :app:lintMobileDebug :app:assembleMobileDebug
```

The APK is written to `app/build/outputs/apk/mobile/debug/app-mobile-debug.apk`. The installed package is `com.aliflix.app`. See the development guide for a side-by-side debug install on a phone that already has the production app.

For development, start with the [code map](docs/ARCHITECTURE.md), then use the [development guide](docs/DEVELOPMENT.md) or the [release guide](docs/RELEASING.md). The [documentation index](docs/README.md) points to feature references and historical validation.

## Downloads, Ask, and playback

- **My Space → Downloads** counts only Aliflix-downloaded items in the Downloads header, shows each item's date, and offers **Properties** in the overflow menu with file name, size, format, and media details. Share works with on-device videos and supported Aliflix downloads (packaging compatible offline HLS tracks as MP4). On-device local videos can also search, download, and save online TMDB subtitles for offline playback.
- **Ask Aliflix** and **Talk** use Gemini 4 Live for model-generated recommendations and conversations. The Worker verifies recommended titles against TMDB. Talk resolves mentioned films and series into poster cards in spoken and typed answers. In-player Talk stages scene evidence while the orb opens and waits for the spoken question to be transcribed before showing or playing a reply. The app can replay the audio once if transcription stalls. Talk opens in text mode when microphone permission is declined. The Worker can start a backup Gemini request when a credential stalls and deliver a single answer.
- **Sync with Audio** is available in both the toolbar **Subtitles** sheet and **More → Audio & subtitles**. One tap can find and download a verified caption in the preferred language when no track is selected. If the current caption cannot be aligned, the player checks same-language alternatives from the stream and online sources before switching. It uses speech anchors and reference captions for Arabic, English, and German, and checks separate scenes for larger timing shifts. **Time Offset** offers a live preview when automatic matching finds insufficient evidence.
- **Streaming sources** fall back to another server or provider when a stream fails, lacks expected audio, or its duration is incompatible with the selected title's known runtime. Recovery keeps the playback position. When in-app sources are exhausted, *Arrival* (2013) offers its official Anthill Films viewing page and *The Exchange* offers its official Netflix listing.
- **Settings → Update → Share APK** opens the Android share sheet with the installed Aliflix APK.

## Ratings & Metadata Resolution

- **Rotten Tomatoes** (`RottenTomatoesClient`, `RottenTomatoesSearchIndex`): Resolves canonical titles via Rotten Tomatoes' `content_rt` Algolia index (using bundled search-only credentials immediately, refreshing from `/search` only on HTTP 401/403) with year-window (`±2` years), `aka`/`originalTitle`, hyphen/compound normalization, and cast/crew disambiguation, then verifies the single canonical RT page without `Cache-Control: no-cache`. If `www.rottentomatoes.com` blocks, throttles, or times out on mobile, an authoritative verified Algolia `criticsScore` keeps Tomatometer ratings available instead of showing `N/A`.
- **Honest unrated vs. unavailable states**: JSON-LD `AudienceScore` / Popcornmeter blocks are never promoted to Tomatometer scores; titles with `0..4` critic reviews and no Tomatometer score report `NOT_RATED` (`—`) rather than `UNAVAILABLE` (`N/A`), and `0%` Tomatometer scores persist intact across JSON/cache round-trips (`rotten-tomatoes-ratings-v5.json`).
- **IMDb & OMDb**: OMDb currently omits Rotten Tomatoes ratings upstream and supplies awards/metadata; IMDb GraphQL/page resolution and RT run concurrently behind a serialized detail-update lock so late responses cannot clobber verified ratings.

## Visual Surfaces & Borders

- **Tonal layering over decorative borders** (`AliflixSurfaces`, `AliflixTheme`): Cards, chips, pills, poster frames, segmented controls, floating chrome, and player/Talk sheets separate through dark tonal depth and subtle top `ambientHighlight` rather than per-component outlines.
- **Single neutral hairline family** (`AliflixBorder`): Functional strokes (active text-input focus, keyboard/voice focus rings, unchecked choice marks, and video/subtitle preview frames) all share one translucent monochrome white scale (`0.5.dp`) with transparent idle borders so controls never clash with multicolored outlines.

Use playback sources you have permission to access. Source availability and playback capabilities vary by provider.
