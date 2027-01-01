package com.aliflix.app.player

fun browserCompatibleUserAgent(userAgent: String): String =
    userAgent
        .replace(Regex(""";\s*wv(?=\))""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Version/4\.0""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+Aliflix(?:Android|TV)/[^\s]+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

fun nativePlaybackOriginRules(sourceHost: String): Set<String> =
    (PlaybackNavigationPolicy.defaultApprovedPlaybackHosts + PlaybackNavigationPolicy.moviepirePlayerDocumentHosts + sourceHost)
        .flatMap { host -> listOf("https://$host", "https://*.$host") }.toSet()

/** Observe the provider's own requests. Prefer its HLS multivariant master, retaining AUDIO renditions. */
fun nativeStreamDiscoveryScript(reportVariantsImmediately: Boolean = false): String = """
    (() => {
      if (window.__aliflixStreamDiscovery) return;
      window.__aliflixStreamDiscovery = true;
      let master = null, variant = null, variantAt = 0, reportedUrl = '', reportedRank = 0, releaseHint = '';
      const capturedCaptions = [];
      const seenCaptionUrls = new Set();
      const startedAt = Date.now();
      const isHls = url => /\.m3u8(?:[?#]|$)/i.test(String(url || ''));
      const isIgnoredMedia = url => {
        const s = String(url || '').toLowerCase();
        return /\/videos\/intro(?:-mobile)?\.mp4(?:[?#]|$)/i.test(s) ||
            /cdn\.plyr\.io\/static\/blank\.mp4/i.test(s) ||
            /artplayer\.org\/assets\/sample\//i.test(s);
      };
      const isStaticNonPlaylist = url => /\.(?:js|mjs|css|svg|woff2?|ttf|otf|ico|vtt|srt|json|html?|xml|wasm)(?:[?#]|$)/i.test(String(url || ''));
      const hasReleaseTags = text => /(?:2160p|1440p|1080p|720p|480p|webrip|web-?dl|bluray|bdrip|remux|x264|x265|hevc|10bit|ddp|dd\+|dts|atmos|galaxy|tigx|tgx|psa|mgb|rem-)/i.test(String(text || ''));
      const pickReleaseHint = candidate => {
        const clean = String(candidate || '').trim();
        if (!clean || clean.length > 260) return;
        if (hasReleaseTags(clean) && (!releaseHint || clean.length > releaseHint.length)) releaseHint = clean;
      };
      const addCaption = (rawUrl, lang, label) => {
        try {
          if (capturedCaptions.length >= 60) return;
          const resolved = new URL(String(rawUrl || '').trim(), location.href).href;
          if (!/^https:\/\//i.test(resolved) || seenCaptionUrls.has(resolved)) return;
          if (/\b(?:thumb|sprite|preview|storyboard|vtt_thumb)/i.test(resolved)) return;
          const cleanLabel = String(label || lang || '').trim();
          if (/\b(?:forced|thumbnails?|sprites?)\b/i.test(cleanLabel)) return;
          seenCaptionUrls.add(resolved);
          capturedCaptions.push({
            file: resolved,
            language: String(lang || cleanLabel || '').trim(),
            label: cleanLabel || String(lang || '').trim()
          });
        } catch (_) {}
      };
      const inspectDisposition = header => {
        if (!header) return;
        const m = /filename\*?=(?:UTF-8''|utf-8'')?"?([^";\r\n]+)"?/i.exec(String(header));
        if (m && m[1]) {
          try { pickReleaseHint(decodeURIComponent(m[1])); } catch (_) { pickReleaseHint(m[1]); }
        }
      };
      const inspectDocHints = () => {
        try {
          pickReleaseHint(document.title);
          const og = document.querySelector('meta[property="og:title"]');
          if (og) pickReleaseHint(og.getAttribute('content'));
          document.querySelectorAll('track[src]').forEach(t => {
            const kind = String(t.getAttribute('kind') || 'subtitles').toLowerCase();
            if (kind === 'subtitles' || kind === 'captions' || !kind) {
              addCaption(t.getAttribute('src'), t.getAttribute('srclang'), t.getAttribute('label'));
            }
          });
        } catch (_) {}
      };
      inspectDocHints();
      const reportStream = (url, mimeType, rank) => {
        const clean = String(url || '');
        if (!/^https?:\/\//i.test(clean) || isIgnoredMedia(clean) || rank < reportedRank) return;
        inspectDocHints();
        const sameStream = rank === reportedRank && clean === reportedUrl;
        if (sameStream && !releaseHint && capturedCaptions.length === 0) return;
        reportedRank = rank;
        reportedUrl = clean;
        const stream = {
          url: clean,
          mimeType: mimeType || 'application/x-mpegURL',
          referer: location.href,
          manifestKind: rank === 3 ? 'master' : rank === 2 ? 'variant' : 'direct',
          variantWaited: rank === 2 && variantAt > 0 && Date.now() - variantAt >= 450,
          releaseHint: releaseHint || '',
          captions: capturedCaptions.slice(0, 60)
        };
        const bridge = window.AliflixPlaybackProgress;
        if (bridge && typeof bridge.postMessage === 'function') {
          try { bridge.postMessage(JSON.stringify({event: 'aliflix-stream', nativeStream: stream})); } catch (_) {}
        }
      };
      const remember = (url, text) => {
        if (!/^https?:\/\//i.test(String(url || '')) ||
            typeof text !== 'string' || !text.trimStart().startsWith('#EXTM3U')) return;
        // A master carries variant streams or EXT-X-MEDIA audio groups. A child media playlist
        // frequently has only one preselected language; handing it off discards other tracks.
        const isMaster = /^#EXT-X-STREAM-INF:/m.test(text) ||
            /^#EXT-X-MEDIA\s*:\s*TYPE=AUDIO/im.test(text);
        if (isMaster) {
          master = url;
          reportStream(url, 'application/x-mpegURL', 3);
        } else if (!master && url !== variant) {
          variant = url;
          variantAt = Date.now();
        }
      };
      const inspectJsonHints = text => {
        if (typeof text !== 'string' || text.length > 262144) return;
        const trimmed = text.trimStart();
        if (!trimmed.startsWith('{') && !trimmed.startsWith('[')) return;
        const matches = text.match(/"(?:fileName|filename|releaseName|release_name|file_title|title|name|quality|label)"\s*:\s*"([^"\\]{4,220})"/gi);
        if (matches) {
          for (let i = 0; i < Math.min(matches.length, 10); i++) {
            const inner = matches[i].replace(/^"[^"]+"\s*:\s*"/, '').replace(/"$/, '');
            pickReleaseHint(inner);
          }
        }
        if (/"(?:subtitles|captions|tracks)"\s*:/i.test(trimmed)) {
          try {
            const parsed = JSON.parse(trimmed);
            const visit = (node, depth) => {
              if (!node || depth > 4 || capturedCaptions.length >= 60) return;
              if (Array.isArray(node)) {
                for (let i = 0; i < Math.min(node.length, 60); i++) visit(node[i], depth + 1);
                return;
              }
              if (typeof node !== 'object') return;
              const arr = node.subtitles || node.captions || node.tracks;
              if (Array.isArray(arr)) {
                for (let i = 0; i < Math.min(arr.length, 60); i++) {
                  const item = arr[i];
                  if (!item || typeof item !== 'object') continue;
                  const kind = String(item.kind || item.type || '').toLowerCase();
                  if (kind && !/sub|cap|vtt|srt/.test(kind)) continue;
                  const u = item.file || item.url || item.src;
                  if (typeof u === 'string' && /\.(?:vtt|srt|ass)(?:[?#]|$)|sub|cap/i.test(u)) {
                    addCaption(u, item.language || item.lang || item.srclang || item.code, item.label || item.title || item.name);
                  }
                }
              }
              for (const k of ['data', 'result', 'stream', 'sources', 'media']) {
                if (node[k]) visit(node[k], depth + 1);
              }
            };
            visit(parsed, 0);
          } catch (_) {}
        }
      };
      const originalFetch = window.fetch;
      if (originalFetch) window.fetch = function(...args) {
        return originalFetch.apply(this, args).then(response => {
          inspectDisposition(response.headers.get('content-disposition'));
          const type = response.headers.get('content-type') || '';
          const mayBePlaylist = /mpegurl/i.test(type) || isHls(response.url) ||
              ((!type || /^(?:text\/plain|application\/octet-stream|application\/x-mpegurl|application\/vnd\.apple\.mpegurl)/i.test(type)) &&
                  !isStaticNonPlaylist(response.url));
          if (mayBePlaylist) {
            const len = Number(response.headers.get('content-length') || '0');
            if (!(len > 524288)) {
              response.clone().text().then(text => {
                if (text && text.length <= 524288) remember(response.url, text);
              }).catch(() => {});
            }
          } else if (/json/i.test(type)) {
            response.clone().text().then(inspectJsonHints).catch(() => {});
          }
          return response;
        });
      };
      const originalOpen = XMLHttpRequest.prototype.open;
      XMLHttpRequest.prototype.open = function(...args) {
        this.addEventListener('load', () => {
          try {
            inspectDisposition(this.getResponseHeader && this.getResponseHeader('content-disposition'));
            if (this.responseType === '' || this.responseType === 'text') {
              remember(this.responseURL, this.responseText);
              inspectJsonHints(this.responseText);
            } else if (this.responseType === 'arraybuffer' && this.response?.byteLength < 2097152)
              remember(this.responseURL, new TextDecoder().decode(this.response));
          } catch (_) {}
        }, {once: true});
        return originalOpen.apply(this, args);
      };
      window.__aliflixNativeStream = video => {
        if (video?.mediaKeys) return null;
        inspectDocHints();
        if (master) return {url:master, mimeType:'application/x-mpegURL', referer:location.href, manifestKind:'master', releaseHint:releaseHint || ''};
        const src = video ? (video.currentSrc || video.src) : '';
        if (variant) return {url:variant, mimeType:'application/x-mpegURL', referer:location.href, manifestKind:'variant', releaseHint:releaseHint || ''};
        if (/^https?:\/\//i.test(src) && !isIgnoredMedia(src)) return {
          url:src, mimeType:isHls(src) ? 'application/x-mpegURL' : 'video/mp4',
          referer:location.href, manifestKind:isHls(src) ? 'variant' : 'direct', releaseHint:releaseHint || ''
        };
        return null;
      };
      const watcher = window.setInterval(() => {
        if (master) {
          reportStream(master, 'application/x-mpegURL', 3);
          window.clearInterval(watcher);
          return;
        }
        const candidate = window.__aliflixNativeStream(document.querySelector('video'));
        // A progressive file is complete. For HLS, allow a brief window for a multivariant
        // master with alternate audio renditions before accepting a single-variant playlist.
        const variantReady = variantAt > 0 && Date.now() - variantAt >= 450;
        if (candidate && (candidate.mimeType === 'video/mp4' || $reportVariantsImmediately || variantReady || Date.now() - startedAt >= 1600)) {
          reportStream(candidate.url, candidate.mimeType, candidate.manifestKind === 'variant' ? 2 : 1);
        }
        if (Date.now() - startedAt > 60000) window.clearInterval(watcher);
      }, 120);
      window.__aliflixNativeStreamUrl = () => {
        const stream = window.__aliflixNativeStream(document.querySelector('video'));
        return stream ? String(stream.url || '') : '';
      };
    })();
""".trimIndent()
