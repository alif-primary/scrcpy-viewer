package com.example.scrcpyviewer.adb

import android.content.Context
import com.example.scrcpyviewer.util.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * ADB Wire Protocol implementation with host authentication.
 *
 * Connects directly to an `adbd` instance (WiFi debugging) and speaks the
 * ADB protocol: CNXN / AUTH / OPEN / OKAY / WRTE / CLSE.
 *
 * Auth flow implemented:
 *   1. Send CNXN
 *   2. If adbd replies AUTH RSAPUBLICKEY → send our RSA public key (OpenSSH format)
 *   3. If adbd replies AUTH TOKEN → sign the challenge with our private key, send AUTH SIGNATURE
 *   4. adbd replies OKAY → connected (user may need to tap "Allow" on the device)
 *
 * The RSA key pair is generated once and stored in the app's private files
 * (filesDir/adb_keys/) so re-connections reuse the same authorized key.
 *
 * NOTE: Not yet validated end-to-end against a live device in this environment.
 */
class AdbConnection(
    private val host: String,
    private val port: Int = 5555,
    private val timeoutMs: Int = 10000,
    private val context: Context? = null
) {

    private val socket = AtomicReference<Socket?>(null)
    private val inputStream = AtomicReference<InputStream?>(null)
    private val outputStream = AtomicReference<OutputStream?>(null)
    private val connected = AtomicBoolean(false)
    private val authenticated = AtomicBoolean(false)

    /** Lazily generated/loaded RSA key pair used for ADB host auth. */
    private val keyPair by lazy { generateOrLoadKeyPair() }

    private companion object {
        const val ADB_VERSION = 0x01000000
        const val MAX_PAYLOAD = 4096

        const val A_CNXN = 0x4e584e43  // 'CNXN'
        const val A_OPEN = 0x4e45504f  // 'OPEN'
        const val A_OKAY = 0x59414b4f  // 'OKAY'
        const val A_CLSE = 0x45534c43  // 'CLSE'
        const val A_WRTE = 0x45545257  // 'WRTE'
        const val A_AUTH = 0x48545541  // 'AUTH'

        const val ADB_AUTH_TOKEN = 1
        const val ADB_AUTH_SIGNATURE = 2
        const val ADB_AUTH_RSAPUBLICKEY = 3

        const val HEADER_SIZE = 24

        /** Overall handshake deadline (user may need to tap "Allow" on device). */
        const val HANDSHAKE_TIMEOUT_MS = 60000
    }

    data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val data: ByteArray
    )

    /** Result of a connect attempt. */
    enum class ConnectResult {
        OK,              // Handshake complete, authorized
        WAITING_USER,    // Waiting for user to tap "Allow" on device (need retry)
        FAILED,          // Connection/auth failed
        TIMEOUT,         // Handshake timed out
        CONNECT_ERROR,   // Socket connect failed
    }

    /** Connect to adbd, performing full ADB host authentication. */
    fun connect(): ConnectResult {
        var result: ConnectResult = ConnectResult.FAILED
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            sock.tcpNoDelay = true

            socket.set(sock)
            inputStream.set(sock.getInputStream())
            outputStream.set(sock.getOutputStream())
            connected.set(true)

            sendConnect()

            // Handshake loop: CNXN / AUTH challenges / OKAY / CLSE
            val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
            var sentPublicKey = false

            while (System.currentTimeMillis() < deadline) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    Logger.w("AdbConnection", "Handshake timed out")
                    break
                }
                sock.soTimeout = remaining.toInt().coerceAtLeast(1000)

                val msg = readMessage() ?: break
                when (msg.command) {
                    A_CNXN -> {
                        Logger.i("AdbConnection", "Received CNXN - authorized")
                        authenticated.set(true)
                        result = ConnectResult.OK
                        break
                    }
                    A_AUTH -> {
                        when (msg.arg0) {
                            ADB_AUTH_RSAPUBLICKEY -> {
                                if (!sentPublicKey) {
                                    sendPublicKey()
                                    sentPublicKey = true
                                }
                            }
                            ADB_AUTH_TOKEN -> {
                                sendSignature(msg.data)
                            }
                        }
                    }
                    A_OKAY -> {
                        Logger.i("AdbConnection", "Received OKAY - authorized")
                        authenticated.set(true)
                        result = ConnectResult.OK
                        break
                    }
                    A_CLSE -> {
                        Logger.w("AdbConnection", "Received CLSE during handshake")
                        result = ConnectResult.FAILED
                        break
                    }
                }
            }

            if (result == ConnectResult.TIMEOUT) {
                Logger.w("AdbConnection", "Handshake loop ended without OKAY")
            }
            result
        } catch (e: IOException) {
            Logger.e("AdbConnection", "Socket connect failed", e)
            disconnect()
            ConnectResult.CONNECT_ERROR
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Connect failed", e)
            disconnect()
            ConnectResult.FAILED
        } finally {
            // Don't close sock if we succeeded; caller owns the socket
            if (result != ConnectResult.OK) {
                sock?.close()
                socket.set(null)
                inputStream.set(null)
                outputStream.set(null)
                connected.set(false)
            }
        }
    }

    private fun sendConnect() {
        val payload = "${host}:${port}\u0000".toByteArray(StandardCharsets.US_ASCII)
        val magic = A_CNXN xor 0xFFFFFFFF.toInt()
        val header = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(A_CNXN)                         // command
            putInt(ADB_VERSION)                    // arg0 - protocol version
            putInt(MAX_PAYLOAD)                    // arg1 - max payload size
            putInt(payload.size)                   // dataLength
            putInt(calculateChecksum(payload))    // dataChecksum
            putInt(magic)                          // magic
            put(payload)                           // data
        }.array()
        writeFully(header)
    }

    /** Send our RSA public key in OpenSSH format as AUTH RSAPUBLICKEY. */
    private fun sendPublicKey() {
        val kp = keyPair
        val pubKey = kp.public as RSAPublicKey
        val n = pubKey.modulus
        val e = pubKey.publicExponent

        fun intBytes(v: Int): ByteArray {
            val out = ByteArray(4)
            out[0] = ((v shr 24) and 0xFF).toByte()
            out[1] = ((v shr 16) and 0xFF).toByte()
            out[2] = ((v shr 8) and 0xFF).toByte()
            out[3] = (v and 0xFF).toByte()
            return out
        }

        fun stringBytes(s: String): ByteArray {
            val b = s.toByteArray(StandardCharsets.US_ASCII)
            val lenBytes = ByteArray(4)
            lenBytes[0] = ((b.size shr 24) and 0xFF).toByte()
            lenBytes[1] = ((b.size shr 16) and 0xFF).toByte()
            lenBytes[2] = ((b.size shr 8) and 0xFF).toByte()
            lenBytes[3] = (b.size and 0xFF).toByte()
            return lenBytes + b
        }

        val modulusBytes = n.toByteArray()
        val paddedModulus = if (modulusBytes.isNotEmpty() && (modulusBytes[0].toInt() and 0x80) != 0) {
            byteArrayOf(0) + modulusBytes
        } else {
            modulusBytes
        }

        val blob = stringBytes("ssh-rsa") + stringBytes("ssh-rsa") + intBytes(0) + intBytes(65537) + intBytes(paddedModulus.size) + paddedModulus
        val b64 = Base64.getEncoder().encodeToString(blob)
        val sshKey = "ssh-rsa $b64 scrcpy-viewer@android"
        val payload = sshKey.toByteArray(StandardCharsets.US_ASCII)
        sendMessage(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, payload)
        Logger.i("AdbConnection", "Sent RSAPUBLICKEY")
    }

    /** Sign the auth token and send as AUTH SIGNATURE. */
    private fun sendSignature(token: ByteArray) {
        try {
            val kp = keyPair
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(kp.private)
            sig.update(token)
            val signature = sig.sign()
            sendMessage(A_AUTH, ADB_AUTH_SIGNATURE, 0, signature)
            Logger.i("AdbConnection", "Sent AUTH SIGNATURE")
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Failed to sign auth token", e)
        }
    }

    /** Open a service (e.g. "shell:cmd", "sync:", "shell:", "jsp:"). Returns local id or null. */
    fun openService(service: String): Int? {
        return try {
            val payload = service.toByteArray(StandardCharsets.US_ASCII)
            sendMessage(A_OPEN, 1, 0, payload)
            val response = readMessage()
            if (response?.command == A_OKAY) response.arg0 else null
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Open service failed: $service", e)
            null
        }
    }

    fun write(localId: Int, remoteId: Int, data: ByteArray): Boolean {
        return try {
            sendMessage(A_WRTE, localId, remoteId, data)
            val response = readMessage()
            response?.command == A_OKAY
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Write failed", e)
            false
        }
    }

    fun read(): AdbMessage? = readMessage()

    fun close(localId: Int, remoteId: Int): Boolean {
        return try {
            sendMessage(A_CLSE, localId, remoteId, byteArrayOf())
            val response = readMessage()
            response?.command == A_OKAY
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Close failed", e)
            false
        }
    }

    /** Execute a shell command, collecting output until stream closes. */
    fun shell(command: String): String? {
        val localId = openService("shell:$command") ?: return null

        val output = StringBuilder()
        try {
            while (true) {
                val msg = readMessage() ?: break
                when (msg.command) {
                    A_WRTE -> {
                        output.append(String(msg.data, StandardCharsets.UTF_8))
                        sendMessage(A_OKAY, msg.arg1, msg.arg0, byteArrayOf())
                    }
                    A_CLSE -> {
                        sendMessage(A_CLSE, msg.arg1, msg.arg0, byteArrayOf())
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Shell read error", e)
        }
        return output.toString()
    }

    /**
     * Open a shell service and start a long-running process (e.g. scrcpy-server)
     * without waiting for the process to exit. The ADB shell session is kept open.
     */
    fun startShellProcess(command: String): Boolean {
        return try {
            val localId = openService("shell:") ?: return false
            val data = (command + "\n").toByteArray(Charsets.UTF_8)
            sendMessage(A_WRTE, localId, 0, data)
            true
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Start shell process failed: $command", e)
            false
        }
    }

    /**
     * Push a local file to a remote path using the ADB sync service.
     */
    fun pushFile(localFile: File, remotePath: String, mode: Int = 420): Boolean {
        return try {
            if (!connected.get()) return false
            val localId = openService("sync:") ?: return false

            val sendCmd = ("SEND\t$remotePath\t$mode\n").toByteArray(Charsets.UTF_8)
            if (!write(localId, 0, sendCmd)) {
                close(localId, 0)
                return false
            }

            FileInputStream(localFile).use { input ->
                val buf = ByteArray(64 * 1024)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    if (!write(localId, 0, buf.copyOf(n))) {
                        close(localId, 0)
                        return false
                    }
                }
            }

            if (!write(localId, 0, "DONE\n".toByteArray(Charsets.UTF_8))) {
                close(localId, 0)
                return false
            }
            close(localId, 0)
            Logger.i("AdbConnection", "Push done: $remotePath")
            true
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Push failed", e)
            false
        }
    }

    // ---- low-level ----

    private fun sendMessage(command: Int, arg0: Int, arg1: Int, data: ByteArray) {
        val checksum = calculateChecksum(data)
        val magic = command xor 0xFFFFFFFF.toInt()

        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(data.size)
            putInt(checksum)
            putInt(magic)
        }.array()

        writeFully(header)
        if (data.isNotEmpty()) writeFully(data)
    }

    private fun readMessage(): AdbMessage? {
        val `in` = inputStream.get() ?: return null

        val header = ByteArray(HEADER_SIZE)
        readFully(`in`, header)

        val headerBuf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = headerBuf.getInt()
        val arg0 = headerBuf.getInt()
        val arg1 = headerBuf.getInt()
        val dataLength = headerBuf.getInt()
        val checksum = headerBuf.getInt()
        val magic = headerBuf.getInt()

        if (magic != (command xor 0xFFFFFFFF.toInt())) {
            Logger.w("AdbConnection", "Invalid magic in ADB message")
            return null
        }

        val data = if (dataLength > 0) {
            val buf = ByteArray(dataLength)
            readFully(`in`, buf)
            if (calculateChecksum(buf) != checksum) Logger.w("AdbConnection", "Checksum mismatch")
            buf
        } else byteArrayOf()

        return AdbMessage(command, arg0, arg1, data)
    }

    private fun writeFully(data: ByteArray) {
        val out = outputStream.get() ?: throw IOException("Not connected")
        out.write(data)
        out.flush()
    }

    private fun readFully(`in`: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = `in`.read(buffer, offset, buffer.size - offset)
            if (read == -1) throw IOException("EOF")
            offset += read
        }
    }

    private fun calculateChecksum(data: ByteArray): Int {
        var sum = 0L
        for (b in data) sum += (b.toInt() and 0xFF)
        return (sum and 0xFFFFFFFFL).toInt()
    }

    // ---- RSA key management ----

    private fun generateOrLoadKeyPair(): KeyPair {
        val dir = context?.filesDir?.let { File(it, "adb_keys") }
            ?: throw IllegalStateException("AdbConnection needs a Context to store keys")
        dir.mkdirs()

        val privFile = File(dir, "adbkey")
        val pubFile = File(dir, "adbkey.pub")

        // Try to load existing keys
        val loaded = loadKeyPair(dir, ksf = KeyFactory.getInstance("RSA"))
        if (loaded != null) return loaded

        // Generate a fresh 2048-bit RSA key pair
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()

        // Persist: private key (PKCS#8 DER), public key (X.509 SPKI DER)
        val privEncoded = kp.private.encoded ?: throw IOException("Private key encoding is null")
        val pubEncoded = kp.public.encoded ?: throw IOException("Public key encoding is null")
        FileOutputStream(privFile).use { fos -> fos.write(privEncoded) }
        FileOutputStream(pubFile).use { fos -> fos.write(pubEncoded) }

        Logger.i("AdbConnection", "Generated new ADB host key in ${dir.absolutePath}")
        return kp
    }

    private fun loadKeyPair(dir: File, ksf: KeyFactory): KeyPair? {
        return try {
            val privFile = File(dir, "adbkey")
            val pubFile = File(dir, "adbkey.pub")
            if (!privFile.exists() || !pubFile.exists()) return null

            val privDer = privFile.readBytes()
            val pubDer = pubFile.readBytes()
            val privKey = ksf.generatePrivate(PKCS8EncodedKeySpec(privDer))
            val pubKey = ksf.generatePublic(X509EncodedKeySpec(pubDer))
            KeyPair(pubKey, privKey)
        } catch (e: Exception) {
            Logger.w("AdbConnection", "Failed to load stored ADB key, will regenerate", e)
            null
        }
    }

    fun isConnected(): Boolean = connected.get()
    fun isAuthenticated(): Boolean = authenticated.get()

    fun disconnect() {
        try { socket.get()?.close() } catch (e: Exception) { /* ignore */ }
        socket.set(null)
        inputStream.set(null)
        outputStream.set(null)
        connected.set(false)
        authenticated.set(false)
    }
}
