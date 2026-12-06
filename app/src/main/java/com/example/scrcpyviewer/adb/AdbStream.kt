package com.example.scrcpyviewer.adb

import java.io.InputStream
import java.io.OutputStream

/**
 * A single ADB stream (one OPEN/OKAY session) on top of an [AdbConnection].
 *
 * ADB multiplexes streams over one transport, but this client uses one stream
 * per connection so that blocking reads (video) and writes (control) never
 * race on the socket. Services such as `localabstract:scrcpy` and `shell:...`
 * are exposed through [AdbConnection.openStream].
 */
class AdbStream internal constructor(
    private val connection: AdbConnection,
    private val localId: Int,
    private val remoteId: Int
) {

    private val queue = ArrayDeque<ByteArray>()
    private var closed = false

    val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (closed && queue.isEmpty()) return -1
            while (queue.isEmpty()) {
                if (!pump()) return -1
            }
            val head = queue.first()
            val n = minOf(len, head.size)
            System.arraycopy(head, 0, b, off, n)
            if (n == head.size) {
                queue.removeFirst()
            } else {
                queue[0] = head.copyOfRange(n, head.size)
            }
            return n
        }

        override fun available(): Int = queue.sumOf { it.size }
    }

    val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw java.io.IOException("Stream closed")
            var written = 0
            while (written < len) {
                val n = minOf(len - written, AdbConnection.MAX_PAYLOAD)
                val chunk = b.copyOfRange(off + written, off + written + n)
                connection.sendMessage(AdbConnection.A_WRTE, localId, remoteId, chunk)
                written += n
            }
        }

        override fun flush() { /* ADB writes are unbuffered */ }
    }

    /** Block until the peer sends data, flow-control OKAY, or closes the stream. */
    private fun pump(): Boolean {
        while (true) {
            val msg = connection.readMessage()
            if (msg == null) {
                closed = true
                return false
            }
            // Messages from adbd carry our local id in arg1. Ignore traffic
            // belonging to other streams on the same transport.
            if (msg.arg1 != localId) continue
            when (msg.command) {
                AdbConnection.A_WRTE -> {
                    // Acknowledge so adbd can keep sending.
                    connection.sendMessage(AdbConnection.A_OKAY, localId, remoteId, byteArrayOf())
                    if (msg.data.isNotEmpty()) {
                        queue.addLast(msg.data)
                        return true
                    }
                }
                AdbConnection.A_CLSE -> {
                    closed = true
                    return false
                }
                else -> {
                    // OKAY is ADB flow control from the peer: nothing to read.
                }
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            connection.sendMessage(AdbConnection.A_CLSE, localId, remoteId, byteArrayOf())
        } catch (e: Exception) {
            // Connection may already be gone.
        }
    }
}
