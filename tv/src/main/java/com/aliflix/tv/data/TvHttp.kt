package com.aliflix.tv.data

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun InputStream.readLimited(limit: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val n = read(chunk)
        if (n < 0) return result.toByteArray()
        if (result.size() + n > limit) throw IOException("Response too large")
        result.write(chunk, 0, n)
    }
}

// Cancellation also stops a pending DNS/connect/read from holding up another candidate.
internal suspend fun OkHttpClient.fetch(request: Request, limit: Int = 2 * 1024 * 1024): ByteArray =
    fetchWithFinalUrl(request, limit).second

internal suspend fun OkHttpClient.fetchWithFinalUrl(
    request: Request,
    limit: Int = 2 * 1024 * 1024,
): Pair<String, ByteArray> =
    readResponse(request) { response ->
        val body = response.body ?: throw IOException("No body")
        if (body.contentLength() > limit) throw IOException("Response too large")
        response.request.url.toString() to body.byteStream().readLimited(limit)
    }

internal suspend fun <T> OkHttpClient.readResponse(request: Request, read: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        read(it)
                    }
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                    return
                }
                continuation.resume(result)
            }
        })
    }
