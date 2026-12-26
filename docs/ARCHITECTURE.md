# Aliflix code map

Most Android Kotlin lives under `app/src/{main,mobile}/java/com/aliflix/app/`. Both source sets compile into the phone app. The retained `mobile` flavor keeps the published Gradle tasks, APK paths, native binaries, and validation scripts compatible.

| Task | Start with |
| --- | --- |
| Launch, navigation, and cross-screen state | [MainActivity](../app/src/main/java/com/aliflix/app/MainActivity.kt), [AliflixApp](../app/src/main/java/com/aliflix/app/ui/AliflixApp.kt), [AliflixViewModel](../app/src/main/java/com/aliflix/app/AliflixViewModel.kt) |
| Home, hero, and shelves | [HomeScreen](../app/src/main/java/com/aliflix/app/ui/HomeScreen.kt), `data/HomeSnapshotStore.kt` |
| Search, category filters, and Ask | [DiscoverScreen](../app/src/main/java/com/aliflix/app/ui/discover/DiscoverScreen.kt), `ui/discover/DiscoverCatalogue.kt`, `ui/discover/UnifiedAskAliflix.kt` |
| Details, cast, episodes, and ratings | [DetailScreen](../app/src/main/java/com/aliflix/app/ui/DetailScreen.kt), [BrowseScreens](../app/src/main/java/com/aliflix/app/ui/BrowseScreens.kt), `data/CatalogClient.kt`, `data/omdb/` |
| My Space, history, settings, and updater | [MySpaceScreen](../app/src/main/java/com/aliflix/app/ui/MySpaceScreen.kt), `ui/MobileSettingsScreen.kt`, `data/LibraryStore.kt`, `update/AppUpdateManager.kt` |
| Accounts and Firestore sync | `main/account/AccountRepository.kt`, [FirebaseAccountSyncRepository](../app/src/mobile/java/com/aliflix/app/account/FirebaseAccountSyncRepository.kt), [Firestore rules](../firestore.rules) |
| Player, downloads, and Cast | See Playback below. Downloads live in [mobile/downloads](../app/src/mobile/java/com/aliflix/app/downloads/) and Cast in the [mobile player package](../app/src/mobile/java/com/aliflix/app/player/). |
| Talk conversation and player scene context | [TalkVoiceActivity](../app/src/mobile/java/com/aliflix/app/talk/TalkVoiceActivity.kt), `TalkVoiceSession.kt`, `TalkSceneContext.kt`, `mobile/player/PlayerSceneMemory.kt` |
| Worker endpoints, provider routing, and schemas | [src/index.ts](../recommendation-worker/src/index.ts), `src/askResearch.ts`, `src/talk.ts`, `src/talkProviders.ts`, `src/schemas.ts`, [wrangler.jsonc](../recommendation-worker/wrangler.jsonc) |

## Playback

1. `AliflixApp` dispatches a `PlaybackSelection` under [PlaybackNavigationPolicy](../tv-link/src/main/java/com/aliflix/app/player/PlaybackNavigationPolicy.kt).
2. Native playback enters [NativePlayerActivity](../app/src/mobile/java/com/aliflix/app/player/NativePlayerActivity.kt). [NativeStreamResolver](../app/src/mobile/java/com/aliflix/app/player/NativeStreamResolver.kt) resolves provider streams. [NativePlaybackService](../app/src/mobile/java/com/aliflix/app/player/NativePlaybackService.kt) owns the Media3 session.
3. [WebPlayerController](../app/src/main/java/com/aliflix/app/player/WebPlayerController.kt) runs headless provider resolution and drives the visible fallback in [WebPlayerScreen](../app/src/main/java/com/aliflix/app/player/WebPlayerScreen.kt). [MoviepireWebScripts](../app/src/main/java/com/aliflix/app/player/MoviepireWebScripts.kt) holds that provider's WebView scripts. Both route families share selection, progress, and subtitle primitives. Use the existing compatibility and fallback tests before changing provider dispatch.

## Android TV

[TvActivity](../tv/src/main/java/com/aliflix/tv/TvActivity.kt) handles the remote and [phone handoff](../app/src/mobile/java/com/aliflix/app/tv/TvLinkDialog.kt).
[TvPlayerEngine](../tv/src/main/java/com/aliflix/tv/TvPlayerEngine.kt) owns the Media3 session and checks the first frame.
[TvStreamResolver](../tv/src/main/java/com/aliflix/tv/playback/TvStreamResolver.kt) uses the shared [embed routes](../tv-link/src/main/java/com/aliflix/app/player/NativeEmbedRoutes.kt) and navigation policy.
[TvWebResolver](../tv/src/main/java/com/aliflix/tv/playback/TvWebResolver.kt) shares [stream discovery](../tv-link/src/main/java/com/aliflix/app/player/NativeStreamDiscovery.kt) with the phone.
TV device tests live in `tv/src/androidTest`. The wire format and shared playback primitives live in `tv-link`.

## In-player Talk 2.0

`PlayerSceneMemory` owns the current cut, pause and earlier pictures. At speech onset `TalkEpisodeMemory` looks for distinctive words from the most recent exchange in the earlier dialogue. This first pass works before transcription and can find a setup outside the recent five minutes. It also supplies a fallback if the model skips a lookup. See [MovieChat](https://openaccess.thecvf.com/content/CVPR2024/papers/Song_MovieChat_From_Dense_Token_to_Sparse_Memory_for_Long_Video_CVPR_2024_paper.pdf) for background on combining recent video with longer memory.

`TalkVoiceSession` handles the blocking `scene_evidence` call from Live. Question-specific recall, source retrieval and deeper analysis overlap. Local evidence gets a short grace period for analysis. Missing evidence and unresolved roles can wait longer within the turn deadline. `TalkStoryContext` clamps packets to the pause, with up to four frames, 5,000 dialogue cues, 320 characters per cue and 120,000 characters in total. A late retrieval result cannot overwrite grounded analysis. [Gemini Live tool calling](https://ai.google.dev/gemini-api/docs/live-tools)

The answer resolves speaker, listener, owner, maker, target and blame separately using exchanges in order, including denials and corrections. Recall carries the previous question at the same pause, even when that turn needed no tool. The visual journal keeps frames around short sound cues, and the compiler can use them to explain an earlier recording or screen insert. `scene_attention` points only on the active frame and turn. Playback commands have separate authorization.

New Talk clients advertise `voiceModelConfig` when asking the Worker for a session. The Worker selects Gemini Live 1 and mints a constrained token. `TALK_LIVE_MODEL` can switch new sessions back to Gemini 4 Live. Previous APKs still receive Gemini 4 Live. Both modes default to Fola for new clients and honor an existing voice preference. The same credential pool serves both modes and can move a reconnect to another project without closing Talk.

Both normal Talk buttons start Gemini Live 1. Discover keeps its floating orb and the player keeps the draggable orb over the paused frame. The optional Duplex engine shares those controls. Switching back to Live 1 releases WebRTC capture before starting native audio for scene evidence and player commands. The Worker pins both stages of [WebRTC negotiation](https://aistudio.google.com/docs/live-api/live-interactions#webrtc) to one project.

The original five secret bindings and numbered Cloudflare secrets `GEMINI_API_KEY_6` through `GEMINI_API_KEY_16` form one pool. Only populated, distinct values participate. Updating a secret affects new sessions without an APK change. Project selection, cooldowns and rotation stay in the Worker. Only a short-lived token or an SDP answer reaches Android.


## Catalogue search

`TmdbClient` rotates to a healthy credential on rejection within the same request. Clients share cooldowns in memory and through best-effort edge POP health entries in `caches.default` keyed by credential digest. Authentication failures cool down for five minutes. Throttling follows Retry-After or ten seconds. Credentials stay on the Worker. [TMDB rate limits](https://developer.themoviedb.org/docs/rate-limiting)

Parallel searches keep successful titles and people when another request fails. Android retries a stalled connection on a fresh pool. `DiscoverCatalogueStore` keeps results visible and retries transient failures while the search or category is active, including on resume. Submitting the same search forces a refresh.

## Code and contracts across boundaries

- When changing Worker payloads, check the Android caller in `main/recommendation/`, `main/data/`, or `mobile/talk/` and the Worker schema and test for that endpoint.
- Keep media IDs and persisted library, playback, provider, and account keys stable across releases. Use existing migrations for older state.
- Android JVM tests live in `app/src/test` and `app/src/testMobile`. Device tests live in `app/src/androidTest` and `app/src/androidTestMobile`. Worker tests live in `recommendation-worker/test`.
