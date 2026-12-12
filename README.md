<h1 align="center">
  <a href="docs/readme/aliflix.mp4?raw=true"><img src="docs/readme/aliflix.webp" width="100%" alt="Aliflix — Movies and series for Android. Watch the 35-second demo."></a>
</h1>

<p align="center">
  <strong>Ask Aliflix what to watch. Then&nbsp;ask&nbsp;what&nbsp;just&nbsp;happened.</strong><br>
  Stream, download and cast movies and series with a live AI companion.
</p>

<p align="center">
  <a href="https://github.com/alishaban144/aliflix-android/releases/latest/download/aliflix-mobile.apk"><img src="docs/readme/download.svg" width="236" alt="Download the latest Aliflix APK"></a>
  <br>
  <sub>Android 10+ · ARM64 · <a href="docs/readme/aliflix.mp4?raw=true">Watch demo</a> · <a href="https://github.com/alishaban144/aliflix-android/releases/latest">Release notes</a></sub>
</p>

## Talk in Discover

Ask for mysteries like *Dark* by voice or text. The orb moves between posters as Talk explains each pick. Interrupt to refine the list or say **“Save the second one”** to add *The OA* to My List.

<picture>
  <source media="(max-width: 640px) and (prefers-reduced-motion: reduce)" srcset="docs/readme/talk-still-mobile.webp">
  <source media="(max-width: 640px)" srcset="docs/readme/talk-mobile.webp">
  <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/talk-still.webp">
  <img src="docs/readme/talk.webp" width="100%" alt="Talk recommends 1899, The OA and Twin Peaks. In the typed conversation, asking about the second pick brings up the premise of The OA.">
</picture>

## Talk in the player

**“What did that envelope say?”** At 02:31 in *Dark*, Talk points to the note and reads it back. Ask why it matters or replay the last exchange. To limit spoilers, Talk draws on [frames, audio and dialogue](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/app/src/mobile/java/com/aliflix/app/player/PlayerSceneMemory.kt) only up to the moment you paused.

<picture>
  <source media="(max-width: 640px)" srcset="docs/readme/scene-mobile.webp">
  <img src="docs/readme/scene.webp" width="100%" alt="In the player, Talk reads the instruction on the envelope to wait until November 4 at 10:13 p.m.">
</picture>

[Play these ten seconds in Aliflix](https://aliflix-recommendations.equable-equipment.workers.dev/scene/tv/70523/1/1/146000/156000?title=Dark&imdb=tt5753856&lang=de&year=2017). **Share Scene** leaves your saved position untouched.

## Sync with Audio

**“Switch to German audio, turn on English subtitles and sync them.”** Talk checks each step in order. You can also tap **Sync with Audio** to correct delays and gradual drift across languages.

<picture>
  <source media="(max-width: 640px)" srcset="docs/readme/subtitles-mobile.webp">
  <img src="docs/readme/subtitles.webp" width="100%" alt="A timing diagram illustrates subtitles moving 100 milliseconds earlier to match speech. The Aliflix player reports a −0.1 second correction on the German audio track.">
</picture>

## More ways to watch

- **Plan a double feature.** Talk can [check runtimes in the background](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/app/src/androidTestMobile/java/com/aliflix/app/talk/TalkAgentGoalDeviceTest.kt) to fit two films and a break into three hours.
- **Watch Together.** Share playback controls while everyone keeps their own source and subtitles.
- **Take a season offline.** Queue ready episodes while Aliflix checks the rest.

## Inside Aliflix

- The **Kotlin** app pairs **Jetpack Compose** with one [Media3 session](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/app/src/mobile/java/com/aliflix/app/player/NativePlaybackService.kt) for streams, downloads and Cast. If a stream fails, another source can resume at the same timestamp.
- A [TypeScript Worker](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/recommendation-worker/src/talk.ts) manages **Gemini 4 Live** sessions with Cloudflare Durable Objects and matches spoken titles to TMDB entries.
- [Silero VAD](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/app/src/mobile/java/com/aliflix/app/player/NeuralSpeechDetector.kt) detects speech on the phone with **ONNX Runtime**. The [sync engine](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/app/src/mobile/java/com/aliflix/app/player/SubtitleAudioSyncEngine.kt) aligns captions by cross-correlation and verifies large shifts across scenes.

[v3.1.233 source](https://github.com/alishaban144/aliflix-android/tree/v3.1.233) · [Code map](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/docs/ARCHITECTURE.md) · [Build and test](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/docs/DEVELOPMENT.md) · [Releasing](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/docs/RELEASING.md) · [All docs](https://github.com/alishaban144/aliflix-android/blob/2a9f049355ea246988e7fc558bf26157cfdcd6ab/docs/README.md)

<sub>Use sources you have permission to access. Playback, downloads and casting depend on the provider.</sub>
