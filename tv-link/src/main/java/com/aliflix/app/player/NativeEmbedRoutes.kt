package com.aliflix.app.player

enum class EmbedFamily { ARROW, SEVEN, MOVIEPIRE }

fun nativeEmbedRoutes(family: EmbedFamily, route: String, entryUrl: String?): List<Pair<String, String>> {
    if (family == EmbedFamily.ARROW) {
        return listOf(
            "Cinezo" to "https://player.cinezo.live/embed/$route",
            "VidRift" to "https://embed.vidrift.net/embed/$route",
            "VidCine" to "https://player.vidcine.net/embed/$route",
            "VidLink" to "https://vidlink.pro/$route",
            "Direct" to checkNotNull(entryUrl),
        )
    }
    if (family == EmbedFamily.SEVEN) {
        return listOf(
            "Atlantic" to "https://atlantic.st/embed/$route",
            "Cinezo" to "https://player.cinezo.live/embed/$route?autoplay=true",
            "VidLink" to "https://vidlink.pro/$route",
            "2Embed" to "https://www.2embed.stream/embed/$route",
            "Direct" to checkNotNull(entryUrl),
        )
    }
    return listOf(
        "Mist" to "https://play.xpass.top/e/$route",
        "Peach" to "https://peachify.net/embed/$route",
        "Nero" to "https://vidfast.vc/$route",
        "VidLink" to "https://vidlink.pro/$route",
        "Mistify" to "https://vaplayer.ru/embed/$route",
        "VidZee" to "https://player.vidzee.wtf/embed/$route",
        "2Embed" to "https://www.2embed.stream/embed/$route",
    )
}

/**
 * Normalizes known embed URLs so background stream extractors start immediately instead of sitting
 * on a paused splash cover (e.g., VidFast redirects `vidfast.pro` -> `vidfast.vc` and defaults to
 * `autoPlay=false` unless `autoPlay=true` is explicitly present).
 */
fun normalizeNativeEmbedUrl(url: String): String {
    val trimmed = url.trim()
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return trimmed
    val host = uri.host?.lowercase(java.util.Locale.ROOT)?.removePrefix("www.") ?: return trimmed
    if (host != "vidfast.pro" && host != "vidfast.vc") return trimmed
    val rewritten = if (host == "vidfast.pro") {
        trimmed.replaceFirst("://vidfast.pro", "://vidfast.vc", ignoreCase = true)
            .replaceFirst("://www.vidfast.pro", "://vidfast.vc", ignoreCase = true)
    } else trimmed
    return if (rewritten.contains("autoPlay=", ignoreCase = true)) rewritten
    else rewritten + (if ('?' in rewritten) "&" else "?") + "autoPlay=true"
}

/** Runs only in the temporary resolver, on approved origins; destroyed after handoff. */
fun nativePreparationScript(): String = """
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
      const selectors = ['#bigPlay', '.jw-bigplay', '#pl_but', '#play_button', '.vjs-big-play-button', '.vjs-poster', '.jw-icon-display', '.jw-display-icon-container', '.plyr__control--overlaid', '#play', '.play-btn', '[data-play]', 'button[aria-label="Play"]', 'button[title="Play Video"]'];
      // Flix has an idle cover before mounting its video; other controls toggle playback.
      if (isHost('vidbolt.xyz')) selectors.unshift('.embed-idle__play-btn');
      // Peach uses an icon-only overlay with no accessible label; target that play cover only.
      if (isHost('peachify.top') || isHost('peachify.net')) selectors.unshift('div.bg-black\\/30.visible > button.pointer-events-auto');
      const prepare = () => {
        if (isHost('flixer.gd') && window.CSS && CSS.supports('selector(:has(*))')) {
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
