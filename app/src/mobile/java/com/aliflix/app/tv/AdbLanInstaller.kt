package com.aliflix.app.tv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import java.util.Base64
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Pure-Kotlin standard ADB-over-TCP client for pushing and installing aliflix-tv.apk onto
 * Android TVs on the same Wi-Fi network that have standard Network Debugging enabled.
 * Always triggers the TV's official system authorization prompt ("Allow USB debugging?").
 */
internal object AdbLanInstaller {
    private const val A_CNXN = 0x4E584E43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4E45504F
    private const val A_OKAY = 0x59414B4F
    private const val A_CLSE = 0x45534C43
    private const val A_WRTE = 0x45545257
    private const val A_VERSION = 0x01000000
    private const val MAX_DATA = 256 * 1024

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    private data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    suspend fun installApk(
        context: Context,
        host: String,
        port: Int,
        apkFile: File,
        onStatus: (String) -> Unit,
        onProgress: (Int) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val keyPair = loadOrCreateKeyPair(context)
            onStatus("Connecting…")
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 5_000)
                socket.soTimeout = 45_000
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()

                // 1. Handshake (CNXN -> AUTH -> CNXN)
                writeMessage(output, A_CNXN, A_VERSION, MAX_DATA, "host::\u0000".toByteArray(Charsets.US_ASCII))
                var sentSignature = false
                var sentPubKey = false
                while (true) {
                    val msg = readMessage(input)
                    when (msg.command) {
                        A_CNXN -> break
                        A_AUTH -> {
                            if (msg.arg0 == AUTH_TOKEN) {
                                if (!sentSignature) {
                                    sentSignature = true
                                    val sig = signToken(keyPair, msg.payload)
                                    writeMessage(output, A_AUTH, AUTH_SIGNATURE, 0, sig)
                                } else if (!sentPubKey) {
                                    sentPubKey = true
                                    onStatus("Accept on TV")
                                    val pubBytes = encodeAdbPublicKey(keyPair.public as RSAPublicKey)
                                    writeMessage(output, A_AUTH, AUTH_RSAPUBLICKEY, 0, pubBytes)
                                } else {
                                    error("Denied")
                                }
                            } else {
                                error("Auth failed")
                            }
                        }
                        else -> error("Unavailable")
                    }
                }

                // 2. Push APK over sync: protocol to /data/local/tmp/aliflix-tv.apk
                val remotePath = "/data/local/tmp/aliflix-tv.apk"
                onStatus("Uploading…")
                val syncRemoteId = openStream(input, output, localId = 1, destination = "sync:")
                sendFileOverSync(input, output, localId = 1, remoteId = syncRemoteId, remotePath = remotePath, file = apkFile, onProgress = onProgress)
                closeStream(output, localId = 1, remoteId = syncRemoteId)

                // 3. Install & launch companion app
                onStatus("Installing…")
                val cmd = "shell:pm install -r -d $remotePath && rm -f $remotePath && monkey -p com.aliflix.tv -c android.intent.category.LEANBACK_LAUNCHER 1"
                val shellOutput = runShell(input, output, localId = 2, destination = cmd)
                check(shellOutput.contains("Success", ignoreCase = true)) {
                    if (shellOutput.contains("INSTALL_FAILED", ignoreCase = true)) "Install failed" else "Install failed"
                }
                onProgress(100)
                onStatus("Installed")
            }
        }
    }

    private fun openStream(input: DataInputStream, output: OutputStream, localId: Int, destination: String): Int {
        writeMessage(output, A_OPEN, localId, 0, (destination + "\u0000").toByteArray(Charsets.UTF_8))
        while (true) {
            val msg = readMessage(input)
            if (msg.command == A_OKAY && msg.arg1 == localId) return msg.arg0
            if (msg.command == A_CLSE && msg.arg1 == localId) error("Refused")
        }
    }

    private fun closeStream(output: OutputStream, localId: Int, remoteId: Int) {
        runCatching { writeMessage(output, A_CLSE, localId, remoteId, ByteArray(0)) }
    }

    private fun sendFileOverSync(
        input: DataInputStream,
        output: OutputStream,
        localId: Int,
        remoteId: Int,
        remotePath: String,
        file: File,
        onProgress: (Int) -> Unit,
    ) {
        fun syncWrite(chunk: ByteArray) {
            writeMessage(output, A_WRTE, localId, remoteId, chunk)
            while (true) {
                val msg = readMessage(input)
                if (msg.command == A_OKAY && msg.arg1 == localId) break
                if (msg.command == A_CLSE && msg.arg1 == localId) error("Disconnected")
            }
        }

        // SEND header: "SEND" + len(path,mode) + "path,0644"
        val spec = "$remotePath,420".toByteArray(Charsets.UTF_8) // 0644 octal = 420
        val sendHdr = ByteBuffer.allocate(8 + spec.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("SEND".toByteArray(Charsets.US_ASCII))
            .putInt(spec.size)
            .put(spec)
            .array()
        syncWrite(sendHdr)

        val total = file.length()
        var sent = 0L
        var lastPct = -1
        val chunkBuf = ByteArray(32 * 1024)
        file.inputStream().buffered(64 * 1024).use { fis ->
            while (true) {
                val n = fis.read(chunkBuf)
                if (n < 0) break
                val dataPkt = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN)
                    .put("DATA".toByteArray(Charsets.US_ASCII))
                    .putInt(n)
                    .put(chunkBuf, 0, n)
                    .array()
                syncWrite(dataPkt)
                sent += n
                if (total > 0) {
                    val pct = ((sent * 100L) / total).toInt().coerceIn(0, 99)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            }
        }

        // DONE packet + mtime
        val donePkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put("DONE".toByteArray(Charsets.US_ASCII))
            .putInt((System.currentTimeMillis() / 1000L).toInt())
            .array()
        syncWrite(donePkt)

        // Read sync response ("OKAY" or "FAIL")
        while (true) {
            val msg = readMessage(input)
            if (msg.command == A_WRTE && msg.arg1 == localId) {
                writeMessage(output, A_OKAY, localId, remoteId, ByteArray(0))
                if (msg.payload.size >= 4) {
                    val id = String(msg.payload, 0, 4, Charsets.US_ASCII)
                    if (id == "OKAY") return
                    if (id == "FAIL") error("Upload failed")
                }
            } else if (msg.command == A_CLSE && msg.arg1 == localId) {
                error("Upload closed")
            }
        }
    }

    private fun runShell(input: DataInputStream, output: OutputStream, localId: Int, destination: String): String {
        val remoteId = openStream(input, output, localId, destination)
        val sb = StringBuilder()
        while (true) {
            val msg = readMessage(input)
            if (msg.arg1 != localId) continue
            when (msg.command) {
                A_WRTE -> {
                    sb.append(String(msg.payload, Charsets.UTF_8))
                    writeMessage(output, A_OKAY, localId, remoteId, ByteArray(0))
                }
                A_CLSE -> {
                    closeStream(output, localId, remoteId)
                    break
                }
            }
        }
        return sb.toString()
    }

    internal fun buildFrame(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
        var checksum = 0
        for (b in payload) checksum += (b.toInt() and 0xFF)
        return ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command)
            .putInt(arg0)
            .putInt(arg1)
            .putInt(payload.size)
            .putInt(checksum)
            .putInt(command.inv())
            .put(payload)
            .array()
    }

    private fun writeMessage(output: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        output.write(buildFrame(command, arg0, arg1, payload))
        output.flush()
    }

    private fun readMessage(input: DataInputStream): AdbMessage {
        val hdr = ByteArray(24)
        input.readFully(hdr)
        val buf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val dataLen = buf.int
        buf.int // checksum
        buf.int // magic
        require(dataLen in 0..MAX_DATA) { "Invalid ADB frame size" }
        val payload = ByteArray(dataLen)
        if (dataLen > 0) input.readFully(payload)
        return AdbMessage(cmd, arg0, arg1, payload)
    }

    private fun signToken(keyPair: KeyPair, token: ByteArray): ByteArray {
        // ADB uses PKCS#1 v1.5 DigestInfo(SHA-1) without double-hashing the raw 20-byte token.
        val sha1Prefix = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )
        val digestInfo = sha1Prefix + token
        val signer = Signature.getInstance("NONEwithRSA")
        signer.initSign(keyPair.private)
        signer.update(digestInfo)
        return signer.sign()
    }

    /** Encodes a 2048-bit RSA public key in Android ADB's 524-byte RSAPublicKey struct format. */
    internal fun encodeAdbPublicKey(pub: RSAPublicKey): ByteArray {
        val modulus = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(modulus.mod(r32).modInverse(r32)).toLong().toInt()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(modulus)

        val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(64) // len in uint32 words (2048 / 32)
        buf.putInt(n0inv)
        writeLittleEndianWords(buf, modulus, 64)
        writeLittleEndianWords(buf, rr, 64)
        buf.putInt(pub.publicExponent.toInt())

        val b64 = Base64.getEncoder().encodeToString(buf.array())
        return "$b64 aliflix@phone\u0000".toByteArray(Charsets.US_ASCII)
    }

    private fun writeLittleEndianWords(buf: ByteBuffer, value: BigInteger, words: Int) {
        var v = value
        val mask = BigInteger.valueOf(0xFFFFFFFFL)
        repeat(words) {
            buf.putInt(v.and(mask).toInt())
            v = v.shiftRight(32)
        }
    }

    private fun loadOrCreateKeyPair(context: Context): KeyPair {
        val privFile = File(context.noBackupFilesDir, "adb-lan-key.pk8")
        val pubFile = File(context.noBackupFilesDir, "adb-lan-key.x509")
        if (privFile.isFile && pubFile.isFile) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                return KeyPair(pub, priv)
            }
        }
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        runCatching {
            privFile.writeBytes(pair.private.encoded)
            pubFile.writeBytes(pair.public.encoded)
        }
        return pair
    }
}
