package com.aliflix.app.player

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.view.Display
import com.aliflix.app.model.*
import org.json.JSONArray
import org.json.JSONObject

internal fun PlaybackSelection.nativeJson(): String = JSONObject().apply {
    put("media", media.toJson()); put("season", seasonNumber); put("episode", episodeNumber)
    put("episodeTitle", episodeTitle); put("provider", source.identity.name); put("baseUrl", source.baseUrl)
    put("episodes", JSONArray().apply { availableEpisodes.forEach { episode ->
        put(JSONObject().put("season", episode.seasonNumber).put("number", episode.number).put("title", episode.title).put("stillPath", episode.stillPath).put("runtime", episode.runtime).put("overview", episode.overview)
            .put("imdbId",episode.imdbId).put("imdbRating",episode.imdbRating).put("imdbVoteCount",episode.imdbVoteCount).put("imdbRatingState",episode.imdbRatingState?.name))
    } })
}.toString()

internal fun nativeSelection(raw: String): PlaybackSelection = JSONObject(raw).let { json ->
    val episodes = json.optJSONArray("episodes") ?: JSONArray()
    val media=Media.fromJson(json.getJSONObject("media"))
    PlaybackSelection(media,
        seasonNumber = if(media.type==MediaType.TV)json.optInt("season",1) else null,
        episodeNumber = if(media.type==MediaType.TV)json.optInt("episode",1) else null,
        episodeTitle = json.optString("episodeTitle").takeIf { it.isNotBlank() && it != "null" },
        availableEpisodes = (0 until episodes.length()).map { index -> episodes.getJSONObject(index).let {
            Episode(it.getInt("season"), it.getInt("number"), it.getString("title"),
                overview = it.optString("overview"), stillPath = it.optString("stillPath").takeIf { path -> path.isNotBlank() && path != "null" }, runtime = it.optString("runtime"),
                imdbId=it.optString("imdbId").takeIf { value->value.matches(Regex("tt[0-9]+")) },
                imdbRating=it.optDouble("imdbRating").takeIf { value->value.isFinite() && value>0 },
                imdbVoteCount=it.optInt("imdbVoteCount").takeIf { _->it.has("imdbVoteCount") && !it.isNull("imdbVoteCount") },
                imdbRatingState=runCatching { RatingSourceState.valueOf(it.optString("imdbRatingState")) }.getOrNull())
        } },
        source = PlaybackSource(
            PlaybackProvider.fromStoredValue(json.getString("provider")) ?: defaultGeneralPlaybackProvider(),
            json.getString("baseUrl"),
        ))
}

// Installed by the mobile room client. Other form factors retain their original launch behavior.
internal var playbackRoomConsent: ((Activity, PlaybackSelection, () -> Unit) -> Unit)? = null
internal fun withPlaybackRoomConsent(activity: Activity, selection: PlaybackSelection, proceed: () -> Unit) {
    playbackRoomConsent?.invoke(activity, selection, proceed) ?: proceed()
}

internal fun launchNativeSelection(
    activity: Activity,
    selection: PlaybackSelection,
    language: String,
    autoSubtitles: Boolean,
    explicitProvider: Boolean = false,
) {
    withPlaybackRoomConsent(activity, selection) {
    activity.startActivity(Intent().setClassName(activity, "com.aliflix.app.player.NativePlayerActivity")
        .putExtra("selection", selection.nativeJson()).putExtra("subtitleLanguage", language)
        .putExtra("playTapElapsedMs", android.os.SystemClock.elapsedRealtime())
        .putExtra("autoSubtitles", autoSubtitles)
        .putExtra("explicitProvider", explicitProvider)
        .putExtra("autoResume", true), nativePhoneLaunchOptions(activity))
    }
}

// Service/notification launches otherwise inherit the last focused (possibly TV) display.
internal fun nativePhoneLaunchOptions(context: android.content.Context? = null): android.os.Bundle =
    (if (context != null)
        ActivityOptions.makeCustomAnimation(context, com.aliflix.app.R.anim.playback_enter, com.aliflix.app.R.anim.playback_exit)
    else ActivityOptions.makeBasic()).setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()

/** Provider labels can include decorations, e.g. 'Vid • HD'. Avoid matching unrelated Videasy. */
internal fun nativeServerRank(label: String): Int = listOf("Vid", "Mist", "Mistify", "Flix", "Peach")
    .indexOfFirst { preferred -> label.trim().matches(Regex("^" + preferred + "(?:\\b|[\\s•-]).*", RegexOption.IGNORE_CASE)) }
    .takeIf { it >= 0 } ?: 5

internal fun orderedNativeServers(servers: List<MoviepireServerOption>): List<MoviepireServerOption> =
    servers.distinctBy { it.key }.sortedBy { nativeServerRank(it.label) }

/** Same public embeds used by Moviepire/7Movies/ArrowTV, avoiding catalogue/bootstrap round trips. */
internal fun preferredNativeEmbeds(selection: PlaybackSelection): List<Pair<String, String>> {
    val route = if (selection.media.type == MediaType.TV) "tv/${selection.media.id}/${selection.seasonNumber ?: 1}/${selection.episodeNumber ?: 1}"
        else "movie/${selection.media.id}"
    if (selection.source.identity == MobilePlaybackProvider.ARROWTV) {
        return listOf(
            "Cinezo" to "https://player.cinezo.live/embed/$route",
            "VidCine" to "https://player.vidcine.net/embed/$route",
            "VidQueen" to "https://vidqueen.st/embed/$route",
            "Direct" to checkNotNull(selection.entryUrl),
        )
    }
    if (selection.source.identity == MobilePlaybackProvider.SEVEN_MOVIES) {
        return listOf(
            "Direct" to checkNotNull(selection.entryUrl),
            "Cinezo" to "https://player.cinezo.live/embed/$route?autoplay=true",
            "Atlantic" to "https://atlantic.st/embed/$route",
            "VidQueen" to "https://player.vidqueen.st/embed/$route",
            "Streamrip" to "https://streamrip.fun/$route",
        )
    }
    if (!selection.source.identity.usesMoviepire) return emptyList()
    return listOf(
        "Vid" to "https://embed.wplay.me/embed/$route",
        "Mist" to "https://play.xpass.top/e/$route",
        "Mistify" to "https://vaplayer.ru/embed/$route",
        "Peach" to "https://peachify.net/embed/$route",
        "Cine" to "https://cinesrc.st/embed/$route",
        "Nero" to "https://vidfast.pro/$route",
    )
}

/** Runs only in the temporary resolver, on approved origins; destroyed after handoff. */
internal fun nativePreparationScript(): String = """
    (() => {
      // Fallback for WebView providers without MUTE_AUDIO, installed before page scripts.
      for (const [name, value] of [['muted', true], ['volume', 0]]) {
        const descriptor = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, name);
        if (descriptor && descriptor.configurable) {
          Object.defineProperty(HTMLMediaElement.prototype, name, {
            configurable: true, get() { return value; },
            set(_) { descriptor.set.call(this, value); }
          });
        }
      }
      for (const type of [window.AudioContext, window.webkitAudioContext]) {
        if (type) type.prototype.resume = function() { return Promise.resolve(); };
      }
      const startedAt = Date.now();
      const deadline = startedAt + 45000;
      const clicked = new WeakMap();
      const host = location.hostname;
      const isHost = name => host === name || host.endsWith('.' + name);
      const selectors = ['.vjs-big-play-button', '.vjs-poster', '.jw-icon-display', '.jw-display-icon-container', '.plyr__control--overlaid', '#play', '.play-btn', '[data-play]', 'button[aria-label="Play"]', 'button[title="Play Video"]'];
      // Flix has an idle cover before mounting its video; other controls toggle playback.
      if (isHost('vidbolt.xyz')) selectors.unshift('.embed-idle__play-btn');
      // Peach uses an icon-only overlay with no accessible label; target that play cover only.
      if (isHost('peachify.top') || isHost('peachify.net')) selectors.unshift('div.bg-black\\/30.visible > button.pointer-events-auto');
      const prepare = () => {
        if (isHost('flixer.gd')) {
          document.querySelectorAll('[role="presentation"]:has(> [aria-labelledby="support-notice-title"]), [class^="fixed z-[60]"]:has(> div.relative > button)').forEach(node => node.remove());
        }
        document.querySelectorAll('video').forEach(video => {
          if (video.mediaKeys) return;
          video.muted = true;
          video.setAttribute('playsinline', '');
          video.preload = 'auto';
          if (video.paused) { const promise = video.play(); if (promise) promise.catch(() => {}); }
        });
        const videoPlaying = Array.from(document.querySelectorAll('video')).some(v => !v.paused && v.readyState >= 2);
        if (!videoPlaying) {
          const button = Array.from(document.querySelectorAll(selectors.join(','))).find(b => !b.disabled && b.getBoundingClientRect().width > 0);
          if (button) {
            const state = clicked.get(button) || { count: 0, at: 0 };
            if (state.count < 3 && Date.now() - state.at > 3000) {
              clicked.set(button, { count: state.count + 1, at: Date.now() }); button.click();
            }
          }
        }
        if (Date.now() < deadline) setTimeout(prepare, Date.now() - startedAt < 3500 ? 200 : 500);
      };
      prepare();
    })();
""".trimIndent()
