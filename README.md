<h1 align="center">
  <a href="https://cdn.jsdelivr.net/gh/alishaban144/aliflix-android@v3.1.234/docs/readme/aliflix.mp4"><img src="docs/readme/aliflix.webp" width="100%" alt="Aliflix — Movies and series for Android. Watch the 35-second demo."></a>
</h1>

<p align="center">
  <strong>Ask Aliflix what to watch. Then&nbsp;ask&nbsp;what&nbsp;just&nbsp;happened.</strong><br>
  Stream, download and cast movies and series with a live AI companion.
</p>

<p align="center">
  <a href="https://github.com/alishaban144/aliflix-android/releases/latest/download/aliflix-mobile.apk"><img src="docs/readme/download.svg" width="236" alt="Download the latest Aliflix APK"></a>
  <br>
  <sub>Android 10+ · ARM64 · <a href="https://cdn.jsdelivr.net/gh/alishaban144/aliflix-android@v3.1.234/docs/readme/aliflix.mp4">Watch demo</a> · <a href="https://github.com/alishaban144/aliflix-android/releases/latest">Release notes</a></sub>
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

**“What did that envelope say?”** At 02:31 in *Dark*, Talk points to the note and reads it back. Ask why it matters or replay the last exchange. To limit spoilers, Talk draws on [frames, audio and dialogue](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/PlayerSceneMemory.kt) only up to the moment you paused.

<a href="https://cdn.jsdelivr.net/gh/alishaban144/aliflix-android@c5f9bcb91ef68d365794c65a0973e0ea9804a3be/docs/readme/talk-player.mp4"><picture>
  <source media="(max-width: 640px)" srcset="docs/readme/scene-mobile.webp">
  <img src="docs/readme/scene.webp" width="100%" alt="Play the conversation. In the player, Talk reads the instruction on the envelope to wait until November 4 at 10:13 p.m.">
</picture></a>

[Watch the conversation](https://cdn.jsdelivr.net/gh/alishaban144/aliflix-android@c5f9bcb91ef68d365794c65a0973e0ea9804a3be/docs/readme/talk-player.mp4) · [Open the scene in Aliflix](https://aliflix-recommendations.equable-equipment.workers.dev/scene/tv/70523/1/1/146000/156000?title=Dark&imdb=tt5753856&lang=de&year=2017)

## Sync with Audio

**“Switch to German audio, turn on English subtitles and sync them.”** Talk checks each step in order. You can also tap **Sync with Audio** to correct delays and gradual drift across languages.

<picture>
  <source media="(max-width: 640px)" srcset="docs/readme/subtitles-mobile.webp">
  <img src="docs/readme/subtitles.webp" width="100%" alt="A timing diagram illustrates subtitles moving 100 milliseconds earlier to match speech. The Aliflix player reports a −0.1 second correction on the German audio track.">
</picture>

## More ways to watch

- **Catch up before the finale.** Tell Talk how much time you have each evening. It schedules unwatched episodes in order and can revise the plan if you miss a night.
- **Watch together in different languages.** Open **More → Watch Together** and invite a friend. Each of you picks a stream and subtitles. Share the controls or hand over hosting.
- **Keep the picture, change the dub.** If another release has the language you want, Aliflix can play its soundtrack over your current video after checking that the cuts match.
- **Send just the scene.** In **More → Share Scene**, trim the start and end and send a link. Your friend can replay that stretch without moving their saved position.
- **Pack a season for a trip.** Choose episodes, quality and subtitles. Queue what’s ready while Aliflix checks the rest, then retry individual episodes without starting over.

## Inside Aliflix

- **Scene memory.** Talk combines [frames, audio and timed dialogue](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/PlayerSceneMemory.kt#L226-L254). Rewind and the [story context stops at the new position](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/testMobile/java/com/aliflix/app/talk/TalkEpisodeMemoryTest.kt#L159-L165). The backend [rejects later revelations and unsupported character names](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/recommendation-worker/test/talk-story.test.ts#L46-L66).
- **Audio across releases.** The player [compares brightness patterns in at least three distinct scenes](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/CompanionTracks.kt#L48-L83) to find a common timeline. Two files with the same runtime can still [fail this check](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/testMobile/java/com/aliflix/app/player/CompanionTracksTest.kt#L19-L28).
- **Voice actions.** A TypeScript service on Cloudflare Workers pairs [spoken recommendations with catalogue IDs](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/recommendation-worker/test/talk-grounding.test.ts#L23-L44). Gemini Live can request [several player actions in sequence](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/recommendation-worker/test/talk-orchestrator.test.ts#L14-L23). Durable Objects keep [longer tasks running after the conversation ends](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/androidTestMobile/java/com/aliflix/app/talk/TalkAgentGoalDeviceTest.kt#L13-L37).
- **Subtitle timing.** [Silero VAD](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/NeuralSpeechDetector.kt) runs on the phone with ONNX Runtime. Cross-correlation between speech and subtitle cues reveals both a fixed delay and gradual drift. [Two scenes excluded from the estimate](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/SubtitleAudioSyncEngine.kt#L177-L189) must confirm a large shift.
- **Shared playback.** Each device [projects the room’s clock onto its own stream](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/party/WatchPartyClient.kt#L305-L319). A viewer who falls 900 ms behind catches up at 1.03× without skipping dialogue. Larger gaps can trigger a seek.
- **Personal recommendations.** The [Kotlin model](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/main/java/com/aliflix/app/recommendation/MobileTasteModel.kt#L115-L154) weighs a recent play at 45% of a like. It keeps the strongest match for each title, so liking a horror film won’t weaken a science fiction recommendation.
- **Android playback.** Jetpack Compose controls a [Media3 session](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/NativePlaybackService.kt) for streaming, offline video and Cast. A [background inspector](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/app/src/mobile/java/com/aliflix/app/player/VideoReleaseInspector.kt) reads track and container details for audio choices and download names.

[v3.1.234 source](https://github.com/alishaban144/aliflix-android/tree/v3.1.234) · [Code map](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/docs/ARCHITECTURE.md) · [Build and test](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/docs/DEVELOPMENT.md) · [Releasing](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/docs/RELEASING.md) · [All docs](https://github.com/alishaban144/aliflix-android/blob/v3.1.234/docs/README.md)
