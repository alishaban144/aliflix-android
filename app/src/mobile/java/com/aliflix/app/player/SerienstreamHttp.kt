package com.aliflix.app.player

import android.webkit.CookieManager
import java.net.URI
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Shared HTTP/2 OkHttp client for origin-scoped provider site calls (Serienstream, Filmo, AniWorld, HiMovies, CineGo).
 * Provider cookies stay strictly on their origin via [CookieManager]; manual redirects never forward a site's session to an unauthorized host.
 */
internal object SerienstreamHttp {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val formMediaType = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()

    fun persistSession() {
        SharedCatalogueHttp.dispatcher.executorService.execute {
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    suspend fun get(url: String, referer: String): AnimeCatalogueHttp.Response {
        var next = url
        repeat(5) {
            val response = request(next, referer)
            if (response.redirect == null) return AnimeCatalogueHttp.Response(response.bytes, response.type, next)
            val target = URI(next).resolve(response.redirect)
            require(target.scheme == "https" && target.userInfo == null && target.host != null)
            require(isProviderSiteRedirect(target) || sameProviderOrigin(URI(next), target)) {
                "Unexpected provider redirect: ${target.host}, path segments=${target.path.split('/').filter { it.isNotBlank() }.map { it.length }}"
            }
            next = target.toString()
        }
        error("Too many provider redirects")
    }

    private data class Response(val bytes: ByteArray, val type: String, val redirect: String? = null)

    suspend fun post(url: String, referer: String, body: String, json: Boolean = false, csrf: String? = null): String {
        require(URI(url).scheme == "https" && URI(url).host == URI(referer).host)
        return String(request(url, referer, body, json, csrf).bytes, Charsets.UTF_8)
    }

    private suspend fun request(
        url: String,
        referer: String,
        body: String? = null,
        json: Boolean = false,
        csrf: String? = null,
    ): Response {
        val config = NetworkPlaybackProfile.current()
        val cookies = CookieManager.getInstance()
        val client = SharedCatalogueHttp.clientWithTimeouts(
            base = SharedCatalogueHttp.noRedirectClient,
            connectTimeoutMs = config.httpConnectTimeoutMs,
            readTimeoutMs = config.httpReadTimeoutMs.coerceAtLeast(6_000),
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", SerienstreamNativeCatalog.USER_AGENT)
            .header("Referer", referer)
        if (body != null) {
            val mediaType = if (json) jsonMediaType else formMediaType
            reqBuilder.post(body.toRequestBody(mediaType))
                .header("Accept", "application/json")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Origin", "${URI(url).scheme}://${URI(url).host}")
            csrf?.let { reqBuilder.header("X-CSRF-TOKEN", it) }
        }
        cookies.getCookie(url)?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Cookie", it) }

        val res = try {
            SharedCatalogueHttp.execute(
                request = reqBuilder.build(),
                okHttpClient = client,
                maxBytes = 8 * 1024 * 1024,
                allowRedirectStatus = true,
                onRttMs = NetworkPlaybackProfile::recordRtt,
                onTransfer = NetworkPlaybackProfile::recordTransfer,
            )
        } catch (http: SharedHttpStatusException) {
            throw ProviderSiteHttpException(http.status, http.host)
        }

        if (res.setCookies.isNotEmpty()) {
            res.setCookies.forEach { cookies.setCookie(url, it) }
            // Retain the provider's own expiry; never extend or manufacture clearance.
            cookies.flush()
        }
        return if (res.status in 300..399) {
            Response(byteArrayOf(), "", res.locationHeader ?: error("Missing redirect"))
        } else {
            Response(res.bytes, res.contentType)
        }
    }
}

internal class ProviderSiteHttpException(val status: Int, host: String) : java.io.IOException("Provider HTTP $status on $host")

internal fun sameProviderOrigin(from: URI, to: URI): Boolean = sameCatalogueOrigin(from, to)

/** Video hosts use both public file documents and tokenized player routes.
 * Authorize the inspected HTTPS origins instead of guessing their URL paths;
 * sessions stay origin-scoped and unrelated redirect destinations remain closed. */
internal fun isProviderSiteRedirect(target: URI): Boolean = isAllowedCatalogueRedirect(target)
