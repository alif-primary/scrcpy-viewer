package com.example.scrcpyviewer.adb

import android.content.Context
import com.example.scrcpyviewer.util.Logger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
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

    internal companion object {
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

        // ADB sync service message ids (little-endian ints).
        const val SYNC_SEND = 0x53454e44   // 'SEND'
        const val SYNC_DATA = 0x44415441   // 'DATA'
        const val SYNC_DONE = 0x444f4e45   // 'DONE'
        const val SYNC_OKAY = 0x4f4b4159   // 'OKAY'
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
            var tokenCount = 0
            var sawClose = false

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
                                tokenCount++
                                if (sentPublicKey) {
                                    // Device is still waiting for the user to
                                    // confirm the key; nothing more to send.
                                    continue
                                }
                                if (tokenCount == 1) {
                                    // Try the stored key first: this succeeds
                                    // for already-authorized devices.
                                    sendSignature(msg.data)
                                } else {
                                    // The signature was refused, so request
                                    // authorization: adbd shows "Allow USB
                                    // debugging?" and replies CNXN once the
                                    // user accepts.
                                    sendPublicKey()
                                    sentPublicKey = true
                                }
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
                        sawClose = true
                        result = ConnectResult.FAILED
                        break
                    }
                }
            }

            if (result == ConnectResult.FAILED && !sawClose) {
                // Ran out of handshake time, typically while the user has not
                // yet tapped "Allow" on the device prompt.
                result = ConnectResult.TIMEOUT
                Logger.w("AdbConnection", "Handshake timed out")
            } else if (result == ConnectResult.OK) {
                Logger.i("AdbConnection", "Authorized")
            }
            // Once authenticated, streams may stay idle (e.g. video pause);
            // blocking reads must not time out.
            if (result == ConnectResult.OK) sock?.soTimeout = 0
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

    /**
     * Send our RSA public key as AUTH RSAPUBLICKEY.
     *
     * adbd decodes this with `android_pubkey_decode()`, which expects the
     * fixed 524-byte Android key blob (see [AdbKeyEncoder]) and the comment
     * after a space. The OpenSSH `ssh-rsa AAAA...` form is rejected.
     */
    private fun sendPublicKey() {
        val pubKey = keyPair.public as RSAPublicKey
        val payload = AdbKeyEncoder
            .androidPubkeyString(pubKey, "scrcpy-viewer@android")
            .toByteArray(StandardCharsets.US_ASCII)
        sendMessage(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, payload)
        Logger.i("AdbConnection", "Sent RSAPUBLICKEY (${payload.size} bytes)")
    }

    /** Sign the auth token and send as AUTH SIGNATURE. adbd verifies with SHA-1. */
    private fun sendSignature(token: ByteArray) {
        try {
            val kp = keyPair
            val sig = Signature.getInstance("SHA1withRSA")
            sig.initSign(kp.private)
            sig.update(token)
            val signature = sig.sign()
            sendMessage(A_AUTH, ADB_AUTH_SIGNATURE, 0, signature)
            Logger.i("AdbConnection", "Sent AUTH SIGNATURE")
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Failed to sign auth token", e)
        }
    }

    /** Monotonic local stream id for this transport. */
    private var nextLocalId = 1

    /**
     * Open an ADB service and return a bidirectional stream.
     *
     * Examples: `localabstract:scrcpy`, `shell:pm list packages`, `sync:`.
     * Returns null when adbd rejects the service or the transport dies.
     */
    fun openStream(service: String): AdbStream? {
        val localId = nextLocalId++
        val payload = service.toByteArray(StandardCharsets.US_ASCII)
        val sock = socket.get()
        return try {
            // Opening a service is a request/response exchange; bound it so a
            // dead adbd cannot hang the calling thread forever.
            sock?.soTimeout = 15000
            sendMessage(A_OPEN, localId, 0, payload)
            var opened: AdbStream? = null
            while (opened == null) {
                val response = readMessage() ?: break
                // Responses carry our local id in arg1; skip traffic for
                // earlier (closed) streams on this transport.
                if (response.arg1 != localId) continue
                when (response.command) {
                    A_OKAY -> opened = AdbStream(this, localId, response.arg0)
                    A_CLSE -> break
                    else -> { /* ignore unrelated packets while opening */ }
                }
            }
            opened
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Open service failed: $service", e)
            null
        } finally {
            // Restore blocking mode for streams that stay idle.
            try {
                sock?.soTimeout = 0
            } catch (ignored: Exception) {
            }
        }
    }

    /** Execute a shell command, collecting output until the stream closes. */
    fun shell(command: String): String? {
        val stream = openStream("shell:$command") ?: return null
        return try {
            stream.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Shell read error", e)
            null
        } finally {
            stream.close()
        }
    }

    /**
     * Start a command through the ADB shell and keep its stream open.
     *
     * The returned [AdbStream] must be kept alive for as long as the process
     * (e.g. scrcpy-server) should run: closing it terminates the shell.
     */
    fun startShellProcess(command: String): AdbStream? {
        return try {
            openStream("shell:$command")
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Start shell process failed: $command", e)
            null
        }
    }

    /**
     * Push a local file to a remote path using the ADB sync service.
     *
     * Implements SEND/OKAY, DATA chunks, DONE(mtime), and the final OKAY,
     * all carried over a single ADB stream.
     */
    fun pushFile(localFile: File, remotePath: String, mode: Int = 420): Boolean {
        val stream = openStream("sync:") ?: return false
        val sock = socket.get()
        try {
            // Bound the final status read; a large push may take a while.
            sock?.soTimeout = 120000
            val out = stream.outputStream
            val inp = stream.inputStream

            // Sync v1: "SEND" + length + "<path>,<mode>".
            out.write(syncSendV1(remotePath, mode))
            out.flush()

            // adbd does not acknowledge SEND; it reads DATA chunks until DONE
            // and only then replies OKAY (or FAIL).
            FileInputStream(localFile).use { input ->
                val buf = ByteArray(64 * 1024)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    val header = ByteArray(8)
                    putIntLe(header, 0, SYNC_DATA)
                    putIntLe(header, 4, n)
                    out.write(header)
                    out.write(buf, 0, n)
                }
            }

            // DONE carries the file modification time as its length field.
            val done = ByteArray(8)
            putIntLe(done, 0, SYNC_DONE)
            putIntLe(done, 4, (localFile.lastModified() / 1000L).toInt())
            out.write(done)
            out.flush()

            val ok = readSyncOkay(inp)
            Logger.i("AdbConnection", "Push $remotePath: ${if (ok) "done" else "failed"}")
            return ok
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Push failed", e)
            return false
        } finally {
            try {
                sock?.soTimeout = 0
            } catch (ignored: Exception) {
            }
            stream.close()
        }
    }

    private fun syncSendV1(path: String, mode: Int): ByteArray {
        // adb's client builds "<path>,<mode>" with %d (decimal); adbd parses it
        // with strtoul(..., base 0), so octal digits here would set wrong bits.
        val spec = "$path,$mode".toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(8 + spec.size)
        putIntLe(payload, 0, SYNC_SEND)
        putIntLe(payload, 4, spec.size)
        System.arraycopy(spec, 0, payload, 8, spec.size)
        return payload
    }

    /** Read an 8-byte sync response; returns true for OKAY. */
    private fun readSyncOkay(input: InputStream): Boolean {
        val response = ByteArray(8)
        readFully(input, response)
        val id = ByteBuffer.wrap(response, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return id == SYNC_OKAY
    }

    private fun putIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    // ---- low-level ----

    @Synchronized
    internal fun sendMessage(command: Int, arg0: Int, arg1: Int, data: ByteArray) {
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

    internal fun readMessage(): AdbMessage? {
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
        // ADB wire protocol checksum is CRC32 over the payload bytes.
        val crc = java.util.zip.CRC32()
        crc.update(data)
        return crc.value.toInt()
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
