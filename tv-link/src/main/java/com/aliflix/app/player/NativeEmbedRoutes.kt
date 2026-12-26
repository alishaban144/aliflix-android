package com.aliflix.app.player

enum class EmbedFamily { ARROW, SEVEN, MOVIEPIRE }

fun nativeEmbedRoutes(family: EmbedFamily, route: String, entryUrl: String?): List<Pair<String, String>> {
    if (family == EmbedFamily.ARROW) {
        return listOf(
            "Cinezo" to "https://player.cinezo.live/embed/$route",
            "VidCine" to "https://player.vidcine.net/embed/$route",
            "VidQueen" to "https://vidqueen.st/embed/$route",
            "Direct" to checkNotNull(entryUrl),
        )
    }
    if (family == EmbedFamily.SEVEN) {
        return listOf(
            "Direct" to checkNotNull(entryUrl),
            "Cinezo" to "https://player.cinezo.live/embed/$route?autoplay=true",
            "Atlantic" to "https://atlantic.st/embed/$route",
            "VidQueen" to "https://player.vidqueen.st/embed/$route",
            "Streamrip" to "https://streamrip.fun/$route",
        )
    }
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
      const selectors = ['.vjs-big-play-button', '.vjs-poster', '.jw-icon-display', '.jw-display-icon-container', '.plyr__control--overlaid', '#play', '.play-btn', '[data-play]', 'button[aria-label="Play"]', 'button[title="Play Video"]'];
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
