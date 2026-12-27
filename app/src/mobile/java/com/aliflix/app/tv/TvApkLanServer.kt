package com.aliflix.app.tv

import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Lightweight LAN HTTP/1.1 server hosted directly from the phone so ANY Android TV
 * on the same Wi-Fi network can download & install aliflix-tv.apk with zero PC and zero Developer Mode.
 */
internal class TvApkLanServer(
    private val apkFile: File,
    private val bindIp: String,
    private val onTransferProgress: (Int) -> Unit = {},
    private val onTransferComplete: () -> Unit = {},
    preferredPort: Int = 8765,
) : Closeable {
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "aliflix-tv-apk-http").apply { isDaemon = true }
    }
    private val serverSocket: ServerSocket = try {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindIp, preferredPort))
        }
    } catch (_: Exception) {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindIp, 0))
        }
    }

    val port: Int get() = serverSocket.localPort
    val downloadUrl: String get() = "http://$bindIp:$port/tv.apk"
    val landingUrl: String get() = "http://$bindIp:$port/"

    @Volatile private var closed = false

    init {
        executor.execute {
            while (!closed && !serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                executor.execute { handleClient(client) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                // Drain headers
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore('?')
                val out = s.getOutputStream()

                if (path == "/tv.apk" || path == "/aliflix-tv.apk") {
                    val size = apkFile.length()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/vnd.android.package-archive\r\n")
                        append("Content-Disposition: attachment; filename=\"aliflix-tv.apk\"\r\n")
                        append("Content-Length: ").append(size).append("\r\n")
                        append("Cache-Control: no-store\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD" && apkFile.isFile) {
                        var sent = 0L
                        var lastPct = -1
                        apkFile.inputStream().buffered(64 * 1024).use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (!closed) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                sent += n
                                if (size > 0) {
                                    val pct = ((sent * 100L) / size).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onTransferProgress(pct)
                                    }
                                }
                            }
                        }
                        out.flush()
                        if (sent == size) onTransferComplete()
                    } else {
                        out.flush()
                    }
                } else {
                    val html = """
                        <!doctype html>
                        <html><head>
                        <meta charset="utf-8">
                        <meta name="viewport" content="width=device-width,initial-scale=1">
                        <meta http-equiv="refresh" content="1;url=/tv.apk">
                        <title>Aliflix TV</title>
                        <style>
                          body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#07080c;color:#f7f5ff;font-family:system-ui,sans-serif}
                          a{display:inline-block;padding:18px 36px;border-radius:14px;background:#6e59d9;color:#fff;text-decoration:none;font-weight:700;font-size:20px}
                        </style></head>
                        <body><a href="/tv.apk">Aliflix TV</a></body></html>
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/html; charset=utf-8\r\n")
                        append("Content-Length: ").append(html.size).append("\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(html)
                    out.flush()
                }
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { serverSocket.close() }
        executor.shutdownNow()
    }
}
