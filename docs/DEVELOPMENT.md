# Development

## Android

Install JDK 17, Android SDK Platform 37 (SDK Manager package `platforms;android-37.0`), Build Tools 36.0.0 or later, and Platform Tools. Use Android Studio or set the SDK path in `local.properties`. Keep the Gradle wrapper as the source of the Gradle version.

From the repository root, run the unit tests, lint and debug build together with [`scripts/verify-build.ps1`](../scripts/verify-build.ps1) on Windows or the Gradle wrapper on Unix.

```powershell
.\scripts\verify-build.ps1
```

```bash
bash gradlew :app:testMobileDebugUnitTest :app:lintMobileDebug :app:assembleMobileDebug
```

The debug APK is written to `app/build/outputs/apk/mobile/debug/app-mobile-debug.apk`. By default it shares the production package name, `com.aliflix.app`. See the side-by-side install instructions below if you already have the signed app.

| Task | Gradle command |
| --- | --- |
| Compile and package | `:app:assembleMobileDebug` |
| JVM tests | `:app:testMobileDebugUnitTest` |
| Single JVM suite | `:app:testMobileDebugUnitTest --tests 'com.aliflix.app.player.NativePlaybackRequestTest'` |
| Android static analysis | `:app:lintMobileDebug` |
| Compile device tests | `:app:assembleMobileDebugAndroidTest` |
| Run on connected device | `:app:connectedMobileDebugAndroidTest` |

Use `bash gradlew` on Unix or `.\gradlew.bat` on Windows. The [benchmark](../benchmark/README.md) has separate setup and device requirements. Reports go under the module's `build/` directory.

For a debug install on a device that already has the signed production app, supply `-Paliflix.testApplicationIdSuffix=.validation` and put a Firebase client that matches `com.aliflix.app.validation` in the ignored `app/src/debug/google-services.json`. Use the same suffix when building the test APK. Remove or relocate that local Firebase override before building the default debug package if it lacks a client entry for `com.aliflix.app`. For local Worker fixtures, debug builds also accept `-Paliflix.testRecommendationBaseUrl=<url>`.

Phone CI uses [the emulator harness](../.github/scripts/test-phone-casting.sh). Many device tests need real streams, Cast, accounts, or voice input. Treat JVM tests and device compilation as separate evidence from end-to-end playback.

## Aliflix TV

The TV companion has its own package, `com.aliflix.tv`, and runs on Android 10 or later. Open it on the TV on the same local network as your phone. In Aliflix Settings, select **Link TV** and scan the TV QR. During a streaming movie or episode, select **More → Play on TV**. The TV resolves its own requests using the supplied media URL, provider headers, and selected playback settings. The phone pauses at the requested position while the TV prepares the stream, and resumes if the handoff fails. The TV remote handles play, pause, seek and Back independently. The phone can close without stopping playback. When external subtitles are present, open the TV controls with the D-pad and select **Sync subtitles**. The matching paused phone player can supply corrected cues while the TV continues playing.

Build and test the TV companion with
`bash gradlew :tv:assembleDebug :tv-link:testDebugUnitTest :tv:lintDebug`.
With an Android TV emulator running, use `bash gradlew :tv:connectedDebugAndroidTest`.
The TV device test uses a local fixture and verifies QR decoding, pinned TLS, one-time pairing, first-frame readiness, corrected subtitles and remote media keys.

## Recommendation Worker

Use Node.js 24 and run `npm ci`, `npm run typecheck` and `npm test` from `recommendation-worker/`. The test configuration is `wrangler.test.jsonc`. Regenerate binding types with `npm run types` when changing the bindings. See `src/types.ts`, `src/talkProviders.ts`, and `wrangler.jsonc` for the current capability and credential requirements. Keep real credentials in local ignored files or deployment secrets.

## Repository checks

[Repository checks](../.github/workflows/checks.yml) runs mobile build, unit tests, Android lint, Worker typecheck and tests, and a whitespace check on changed lines. Editor settings live in [.editorconfig](../.editorconfig). Prefer formatting code as you edit it. Place experiments and temporary screenshots under `.local/` or the ignored output folder used by the test harness.
