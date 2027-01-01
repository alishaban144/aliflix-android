package com.aliflix.app.player

import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class StreamHeaderMode {
    FULL_REFERER,
    ORIGIN_ONLY_REFERER,
    NO_REFERER,
}

object PlaybackNavigationPolicy {
    val defaultApprovedPlaybackHosts = setOf(
        "ramoflix.org",
        "ramoflix.net",
        "moviepire.ru",
        "moviepire.net",
        "moviepire.com",
        "player.vidlove.cc",
        "arrowtv.net",
        "atlantic.bz",
        "atlantic.st",
        "pal.hls.lol",
        "miruro.tv",
        "strm.cx",
        "keeply.top",
        "345movie.nl",
        "456movie.nl",
        "67movie.nl",
        "67movies.nl",
        "67movie.org",
        "67movies.org",
        "67movies.net",
        "7movies.la",
        "7movies.ac",
        "player.videasy.net",
        "player.videasy.to",
        "vidlink.pro",
        "111movies.net",
        "nontongo.win",
        "soap2night.cc",
        "cloudorchestranova.com",
        "movy.sc",
        "cinejoy.pk",
        "vixsrc.to",
        "punkflix.net",
        "2embed.stream",
        "vidsrc.sh",
        "vidsrc.su",
        "vidsrcme.ru",
        "primesrc.me",
        "vidfast.vc",
        "vidfast.pro",
        "vidcore.to",
        "vidnest.org",
        "mapple.fun",
        "vidrock.net",
        "moviepire.co",
        "cinextream.cc",
        "embedbandit.com",
        "frembed.blog",
        "ntwwju5fb.org",
        "hls.lol",
        "lightspeed.hls.lol",
        "aurora.hls.lol",
        "stellarconductornexus.com",
        "vidy.st",
        "vidzee.wtf",
        "player.vidzee.wtf",
        "vidrift.net",
        "embed.vidrift.net",
    )

    /**
     * Host suffixes which are never required for playback. Keep this list deterministic: the
     * WebView client uses it before a response body is executed and the document-start shield
     * mirrors it for dynamically-created script/iframe elements.
     */
    val blockedAdvertisingHosts = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adnxs.com",
        "criteo.com",
        "taboola.com",
        "outbrain.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "monetag.com",
        "adsterra.com",
        "exoclick.com",
        "trafficjunky.net",
        "juicyads.com",
        "clickadu.com",
        "hilltopads.net",
        "realsrv.com",
        "onclicka.com",
        "onclickperformance.com",
        "adskeeper.co.uk",
        "mgid.com",
        "revcontent.com",
        "admaven.com",
        "ad-maven.com",
        "pushground.com",
        "richads.com",
        "evadav.com",
        "zeropark.com",
        "clickaine.com",
        "cpmstar.com",
        "yllix.com",
        "adcash.com",
        "directrev.com",
        // Moviepire wrapper advertising observed in production.
        "balkersestian.com",
        "crowdsynonym.com",
        "push-sdk.com",
        "mploejuiashsatea.com",
        "dcbbwymp1bhlf.cloudfront.net",
        "blowersdialer.com",
        "profitablebutton.com",
        // The default Moviepire (Azute/vidrock) player advertising and redirect helpers.
        "acscdn.com",
        "hebamicmopeds.com",
        "histats.com",
        "sbx-2dl.pages.dev",
        // Advertising/tag hosts observed across Moviepire, 7Movies, and Ramoflix.
        "llvpn.com",
        "penlikejalapa.com",
        "czernik.org",
        "aqle3.com",
        "psychonassoil.com",
        "bumickyhastler.com",
        "reefspt.com",
    )

    private val nativePrepTelemetryHosts = setOf(
        "cloudflareinsights.com",
        "google-analytics.com",
        "googletagmanager.com",
        "sentry.io",
        "clarity.ms",
        "hotjar.com",
        "mc.yandex.ru",
        "cloud.umami.is",
        "umommy.cyou",
        "analytics.vixcloud.cc",
        "a.wing.st",
        "stats.bingr.ac",
        "tagivi.com",
        "spbgc.com",
    )

    private val nativePrepAssetHosts = setOf(
        "image.tmdb.org",
        "fonts.googleapis.com",
        "fonts.gstatic.com",
        "flagcdn.com",
    )

    /**
     * Origins used by Moviepire's selectable embedded players. This is deliberately an origin
     * list, not a network allowlist: video manifests and segments can still come from provider
     * CDNs, while the document-start shield is limited to Moviepire/player documents.
     */
    val moviepirePlayerDocumentHosts = setOf(
        "moviepire.com",
        "moviepire.net",
        "moviepire.ru",
        "moviepire.co",
        "vidrock.ru",
        "videasy.net",
        "vidnest.fun",
        "xpass.top",
        "peachify.top",
        "vidcore.net",
        "vaplayer.ru",
        "zxcstream.xyz",
        "nhdapi.com",
        "cinesrc.st",
        "vidlux.site",
        "vidsrc.cc",
        "cineby.homes",
        "vidup.to",
        "tanime.tv",
        "vixsrc.to",
        "vidify.top",
        "vidking.net",
        "vidrush.net",
        "vidzee.wtf",
        "mapple.uk",
        "anyembed.xyz",
        "rivestream.org",
        "vidlink.pro",
        "vidfast.pro",
        "vidflix.club",
        "vidsrc.su",
        "vidsrc.wtf",
        "vidsrcme.ru",
        "2embed.stream",
        "primesrc.me",
        "frembed.asia",
        "moviesapi.to",
        "111movies.com",
        "autoembed.app",
        "modocine.com",
        "vidplus.to",
        "superflixapi.buzz",
        "uembed.xyz",
    ) + setOf(
        "wplay.me",
        "nextgencloudfabric.com",
        "vidbolt.xyz",
        "vidfast.vc",
        "player.cinezo.live",
        "vidstuck.xyz",
        "bingr.one",
        "embed.vidrift.net",
        "braflix.dev",
        "vidsrc.party",
        "vidstuck.cc",
        "vidvault.tech",
        "vidrock.to",
        "peachify.net",
        "vidcore.io",
        "zxcstream.cc",
        "vsembed.ru",
        "vidy.st",
        "vidprime.top",
        "viduki.net",
        "vidsrc.sh",
        "frembed.cv",
        "zenix.icu",
        "framextv.fun",
        "player.way2movies.xyz",
        "cinemaos.me",
        "superflixapi.boats",
        "player.vidcine.net",
        "vidqueen.st",
        "player.vidqueen.st",
        "streamrip.fun",
        "atlantic.bz",
        "atlantic.st",
        "pal.hls.lol",
        "arrowtv.net",
        "ramoflix.org",
        "furniturebeast.nl",
        "7movies.la",
        "megacloudx.net",
        "miruro.tv",
        "strm.cx",
        "keeply.top",
        "movy.sc",
        "cinejoy.pk",
        "vixsrc.to",
        "punkflix.net",
        "cinextream.cc",
        "vidfast.vc",
        "vidcore.to",
        "vidnest.org",
        "mapple.fun",
        "vidrock.net",
        "moviepire.co",
        "embedbandit.com",
        "frembed.blog",
        "ntwwju5fb.org",
        "2embed.stream",
        "vidsrc.sh",
        "vidsrc.su",
        "vidsrcme.ru",
        "primesrc.me",
        "vidlink.pro",
        "hls.lol",
        "lightspeed.hls.lol",
        "aurora.hls.lol",
        "stellarconductornexus.com",
        "vidy.st",
        "vidzee.wtf",
        "player.vidzee.wtf",
        "vidrift.net",
        "embed.vidrift.net",
    )

    val noRefererStreamHosts: Set<String> = setOf(
        "hakunaymatata.com",
    )

    private val learnedStreamHeaderModes = ConcurrentHashMap<String, StreamHeaderMode>()
    private val learnedStreamHeaderModesByHost = ConcurrentHashMap<String, StreamHeaderMode>()

    private val ephemeralStreamQueryParams = setOf(
        "sign", "sig", "signature", "token", "t", "ts", "time", "exp", "expires", "expire",
        "e", "h", "hash", "hdnts", "key", "auth", "md5", "st", "validto", "token_expires",
        "_aliflix_retry", "nonce", "v", "r", "rnd", "s", "ip", "asn", "u", "n", "k", "p", "l",
        "hdnea", "policy", "key-pair-id", "x-amz-signature", "x-amz-credential",
        "x-amz-date", "x-amz-expires", "x-amz-security-token",
    )

    fun omitsRefererForStreamUrl(url: String): Boolean = runCatching {
        val host = URI(url).cleanHost() ?: return false
        host.matchesAnySuffix(noRefererStreamHosts)
    }.getOrDefault(false)

    private fun refererOriginKey(referer: String): String {
        val clean = referer.trim()
        if (clean.isEmpty()) return ""
        return runCatching { URI(clean) }.getOrNull()?.let { uri ->
            if (!uri.scheme.isNullOrBlank() && !uri.rawAuthority.isNullOrBlank()) {
                "${uri.scheme.lowercase()}://${uri.rawAuthority.lowercase()}"
            } else ""
        }.orEmpty()
    }

    fun preferredStreamHeaderMode(streamUrl: String, referer: String = ""): StreamHeaderMode {
        if (omitsRefererForStreamUrl(streamUrl)) return StreamHeaderMode.NO_REFERER
        val host = runCatching { URI(streamUrl).cleanHost() }.getOrNull().orEmpty()
        if (host.isBlank()) return StreamHeaderMode.FULL_REFERER
        val refOrigin = refererOriginKey(referer)
        if (refOrigin.isNotEmpty()) {
            learnedStreamHeaderModes["$host|$refOrigin"]?.let { return it }
            return learnedStreamHeaderModes[host] ?: StreamHeaderMode.FULL_REFERER
        }
        return learnedStreamHeaderModes[host]
            ?: learnedStreamHeaderModesByHost[host]
            ?: StreamHeaderMode.FULL_REFERER
    }

    fun rememberStreamHeaderMode(streamUrl: String, mode: StreamHeaderMode, referer: String = "") {
        val host = runCatching { URI(streamUrl).cleanHost() }.getOrNull().orEmpty()
        if (host.isBlank()) return
        val refOrigin = refererOriginKey(referer)
        val key = if (refOrigin.isNotEmpty()) "$host|$refOrigin" else host
        if (learnedStreamHeaderModes.size >= 256 && !learnedStreamHeaderModes.containsKey(key)) {
            learnedStreamHeaderModes.clear()
            learnedStreamHeaderModesByHost.clear()
        }
        learnedStreamHeaderModes[key] = mode
        learnedStreamHeaderModesByHost[host] = mode
    }

    fun clearLearnedStreamHeaderModes() {
        learnedStreamHeaderModes.clear()
        learnedStreamHeaderModesByHost.clear()
    }

    fun streamRequestHeadersForMode(referer: String, mode: StreamHeaderMode): Map<String, String> {
        val cleanRef = referer.trim()
        if (cleanRef.isEmpty() || mode == StreamHeaderMode.NO_REFERER) return emptyMap()
        val origin = runCatching { URI(cleanRef) }.getOrNull()?.let { uri ->
            if (!uri.scheme.isNullOrBlank() && !uri.rawAuthority.isNullOrBlank()) {
                "${uri.scheme}://${uri.rawAuthority}"
            } else null
        }
        return when (mode) {
            StreamHeaderMode.FULL_REFERER -> buildMap {
                put("Referer", cleanRef)
                if (origin != null) put("Origin", origin)
            }
            StreamHeaderMode.ORIGIN_ONLY_REFERER -> if (origin != null) {
                mapOf("Referer" to "$origin/", "Origin" to origin)
            } else emptyMap()
            StreamHeaderMode.NO_REFERER -> emptyMap()
        }
    }

    /**
     * Ordered deduplicated header modes starting from the preferred/learned mode for [streamUrl].
     * Modes that yield identical headers (e.g., origin-only when [referer] is already root) are skipped.
     */
    fun fallbackStreamHeaderModes(streamUrl: String, referer: String): List<StreamHeaderMode> {
        val cleanRef = referer.trim()
        if (cleanRef.isEmpty()) return listOf(StreamHeaderMode.NO_REFERER)
        val first = preferredStreamHeaderMode(streamUrl, cleanRef)
        val ordered = listOf(
            first,
            StreamHeaderMode.FULL_REFERER,
            StreamHeaderMode.ORIGIN_ONLY_REFERER,
            StreamHeaderMode.NO_REFERER,
        ).distinct()
        val seenHeaders = mutableSetOf<Map<String, String>>()
        return ordered.filter { mode -> seenHeaders.add(streamRequestHeadersForMode(cleanRef, mode)) }
    }

    /** Builds Referer/Origin headers for media requests, respecting static and dynamically learned host rules. */
    fun streamRequestHeaders(streamUrl: String, referer: String): Map<String, String> =
        streamRequestHeadersForMode(referer, preferredStreamHeaderMode(streamUrl, referer))

    /**
     * Normalizes a stream URL to its underlying CDN file identity (`host + path` plus any
     * non-ephemeral content-identifying query params) so providers wrapping the exact same
     * upstream file with rotated `?sign=&t=&token=` params deduplicate cleanly.
     */
    fun normalizedStreamIdentity(url: String, depth: Int = 0): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val host = uri.cleanHost().orEmpty()
        if (host.isBlank()) return trimmed
        val rawPath = uri.rawPath.orEmpty().trimEnd('/').ifBlank { "/" }
        val query = uri.rawQuery.orEmpty()
        if (query.isNotBlank() && depth < 2) {
            for (part in query.split('&')) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = part.substring(0, idx).lowercase(Locale.ROOT)
                if (key == "url" || key == "src") {
                    val decoded = runCatching { URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrNull().orEmpty()
                    if (decoded.startsWith("https://", true) || decoded.startsWith("http://", true)) {
                        return normalizedStreamIdentity(decoded, depth + 1)
                    }
                }
            }
        }
        val stableParams = if (query.isBlank()) emptyList() else query.split('&').mapNotNull { part ->
            if (part.isBlank()) return@mapNotNull null
            val idx = part.indexOf('=')
            val key = (if (idx >= 0) part.substring(0, idx) else part).lowercase(Locale.ROOT)
            if (key.isBlank() || key in ephemeralStreamQueryParams) null else part
        }.sorted()
        return if (stableParams.isEmpty()) "$host$rawPath" else "$host$rawPath?${stableParams.joinToString("&")}"
    }

    val directEmbedHosts: Set<String> = setOf(
        "atlantic.st",
        "atlantic.bz",
        "2embed.stream",
        "vidsrc.sh",
        "furniturebeast.nl",
        "vidy.st",
        "vidqueen.st",
        "player.vidzee.wtf",
        "ntwwju5fb.org",
        "primesrc.me",
    )

    fun shouldLoadEmbedDirectly(url: String): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.cleanHost() ?: return false
        uri.scheme.equals("https", ignoreCase = true) && host.matchesAnySuffix(directEmbedHosts)
    }.getOrDefault(false)

    /** Rejects site intro bumpers, stock sample/blank videos, and known JPEG-prepended non-standard playlists. */
    fun isIgnoredNonFeatureMediaUrl(raw: String): Boolean = runCatching {
        val uri = URI(raw)
        val host = uri.cleanHost().orEmpty()
        val path = uri.rawPath.orEmpty().lowercase()
        if (host.matchesAnySuffix(setOf("cdn.plyr.io", "artplayer.org"))) return true
        // furniturebeast /plp/ disguises HLS segments with JPEG headers that Media3 cannot demux.
        if (host.matchesAnySuffix(setOf("furniturebeast.nl")) && "/plp/" in path) return true
        listOf(
            "/videos/intro-mobile.mp4",
            "/videos/intro.mp4",
            "/static/blank.mp4",
            "/assets/sample/video.mp4",
        ).any(path::contains)
    }.getOrDefault(false)

    fun isAllowedTopLevel(url: String, customHosts: Set<String> = emptySet()): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.host?.lowercase() ?: return false
        val allHosts = defaultApprovedPlaybackHosts + customHosts
        uri.scheme.equals("https", ignoreCase = true) &&
            allHosts.any { approved ->
                val cleanApproved = approved.lowercase().removePrefix("www.")
                val cleanHost = host.removePrefix("www.")
                cleanHost == cleanApproved || cleanHost.endsWith(".$cleanApproved")
            }
    }.getOrDefault(false)

    fun isBlockedAdResource(url: String): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.cleanHost() ?: return false
        (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
            host.matchesAnySuffix(blockedAdvertisingHosts)
    }.getOrDefault(false)

    /**
     * Moviepire-specific network containment. In addition to known advertising hosts, block the
     * current Azute anti-embed redirect and unambiguous ad/push script paths. Legitimate player
     * pages, manifests, subtitles, video segments, casting scripts, and API calls remain allowed.
     */
    fun isBlockedMoviepireResource(url: String): Boolean = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (isBlockedAdResource(url)) return true

        val host = uri.cleanHost() ?: return false
        val path = uri.rawPath.orEmpty().lowercase()
        if (host.matchesAnySuffix(setOf("vidrock.ru")) && path == "/sbx.js") return true

        val hostLabels = host.split('.')
        val hasUnambiguousAdLabel = hostLabels.any { label ->
            label in setOf(
                "ad",
                "ads",
                "adserver",
                "adservice",
                "clickunder",
                "popunder",
                "pushads",
            )
        }
        val hasUnambiguousAdPath = listOf(
            "/popunder",
            "/clickunder",
            "/push-sdk",
            "/adserver/",
            "/ads/",
        ).any(path::contains)
        hasUnambiguousAdLabel || hasUnambiguousAdPath
    }.getOrDefault(false)

    /** Returns true when a Moviepire child frame navigation must be cancelled synchronously. */
    fun isBlockedMoviepireSubframeNavigation(url: String): Boolean = runCatching {
        if (url.equals("about:blank", ignoreCase = true)) return false
        val scheme = URI(url).scheme?.lowercase() ?: return true
        when (scheme) {
            "http", "https" -> isBlockedMoviepireResource(url)
            // MediaSource playback commonly uses blob URLs, but external-app and script schemes
            // are never needed as frame destinations.
            "blob" -> false
            else -> true
        }
    }.getOrDefault(true)

    /**
     * Filters decorative assets and telemetry during headless native stream discovery without
     * blocking video manifests, scripts, XHR/fetch requests, or disguised media segments.
     */
    fun isNonEssentialNativePreparationRequest(
        url: String,
        requestHeaders: Map<String, String> = emptyMap(),
    ): Boolean = runCatching {
        if (isBlockedMoviepireResource(url)) return true
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.cleanHost() ?: return false
        if (host.matchesAnySuffix(nativePrepTelemetryHosts)) return true
        if (host.matchesAnySuffix(nativePrepAssetHosts)) return true
        val path = uri.rawPath.orEmpty().lowercase()
        if (host == "db.hls.lol" && path.startsWith("/t/p/")) return true
        if (host == "cdnjs.cloudflare.com" && path.contains("font-awesome")) return true
        // Never block .jpg/.png/.webp by extension — some CDNs disguise HLS segments as images.
        if (listOf(".css", ".woff", ".woff2", ".ttf", ".otf", ".eot", ".svg", ".ico").any(path::endsWith)) {
            return true
        }
        val fetchDest = requestHeaders.entries
            .firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
            ?.value?.trim()?.lowercase()
        fetchDest in setOf("image", "font", "style", "manifest")
    }.getOrDefault(false)

    /** Strict playlist URL filter shared by Phone and TV sniffers to ignore subtitles, audio-only, previews, and storyboards. */
    fun isVideoPlaylistUrl(raw: String): Boolean {
        if (isIgnoredNonFeatureMediaUrl(raw)) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) return false
        val path = uri.rawPath.orEmpty().lowercase()
        if (listOf(
                "/sub/",
                "/subs/",
                "/subtitle",
                "/captions",
                "audio_only",
                "audio-only",
                "video_only",
                "iframe",
                "storyboard",
                "preview",
                "trickplay",
            ).any { it in path }
        ) {
            return false
        }
        return path.endsWith(".m3u8") || path.endsWith("/master") ||
            uri.rawQuery.orEmpty().split('&').any { it.equals("format=m3u8", ignoreCase = true) }
    }

    private fun URI.cleanHost(): String? = host?.lowercase()?.removePrefix("www.")

    private fun String.matchesAnySuffix(suffixes: Set<String>): Boolean =
        suffixes.any { suffix -> this == suffix || endsWith(".$suffix") }
}
