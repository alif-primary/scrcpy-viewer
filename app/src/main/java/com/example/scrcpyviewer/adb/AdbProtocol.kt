package com.example.scrcpyviewer.adb

import com.example.scrcpyviewer.util.Logger
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * ADB Wire Protocol implementation.
 *
 * Connects directly to an `adbd` instance (WiFi debugging) and speaks the
 * ADB protocol: CNXN / AUTH / OPEN / OKAY / WRTE / CLSE.
 *
 * NOTE: This is a structural implementation. Callers are responsible for
 * invoking it from a background dispatcher (e.g. Dispatchers.IO). It has not
 * been validated end-to-end against a live device in this environment.
 */
class AdbConnection(
    private val host: String,
    private val port: Int = 5555,
    private val timeoutMs: Int = 10000
) {

    private val socket = AtomicReference<Socket?>(null)
    private val inputStream = AtomicReference<InputStream?>(null)
    private val outputStream = AtomicReference<OutputStream?>(null)
    private val connected = AtomicBoolean(false)
    private val authenticated = AtomicBoolean(false)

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
        const val ADB_AUTH_RSAPUBLICKEY = 3

        const val HEADER_SIZE = 24
    }

    data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val data: ByteArray
    )

    /** Connect to adbd. Returns true if CNXN handshake succeeded. */
    fun connect(): Boolean {
        return try {
            val sock = Socket()
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            sock.tcpNoDelay = true

            socket.set(sock)
            inputStream.set(sock.getInputStream())
            outputStream.set(sock.getOutputStream())
            connected.set(true)

            sendConnect()

            val response = readMessage()
            response?.command == A_CNXN
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Connect failed", e)
            disconnect()
            false
        }
    }

    private fun sendConnect() {
        val payload = "host::\u0000".toByteArray(StandardCharsets.US_ASCII)
        val msg = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(A_CNXN)
            putInt(ADB_VERSION)
            putInt(MAX_PAYLOAD)
            putInt(0) // arg1
            putInt(payload.size)
            putInt(calculateChecksum(payload))
            putInt(A_CNXN xor 0xFFFFFFFF.toInt()) // magic
            put(payload)
        }
        writeFully(msg.array())
    }

    /** Authenticate with a public key. Token-signing auth is not implemented. */
    fun authenticate(publicKey: String): Boolean {
        return try {
            val payload = ("AUTH $publicKey\u0000").toByteArray(StandardCharsets.US_ASCII)
            sendMessage(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, payload)

            val response = readMessage()
            if (response?.command == A_AUTH && response.arg0 == ADB_AUTH_TOKEN) {
                Logger.w("AdbConnection", "Token signature auth required but not implemented")
                return false
            }

            authenticated.set(response?.command == A_OKAY)
            authenticated.get()
        } catch (e: Exception) {
            Logger.e("AdbConnection", "Auth failed", e)
            false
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
                        // Acknowledge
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
     * Push a local file to a remote path using the ADB sync service.
     * NOTE: command string format for SEND/DONE is best-effort and not yet
     * validated against a live adbd in this environment.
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
