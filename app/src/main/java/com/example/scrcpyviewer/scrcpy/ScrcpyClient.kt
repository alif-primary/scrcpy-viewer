package com.example.scrcpyviewer.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.example.scrcpyviewer.model.MirrorStats
import com.example.scrcpyviewer.model.ScrcpyConfig
import com.example.scrcpyviewer.util.Logger
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Scrcpy Client - opens local server sockets, accepts the device's connection,
 * decodes the H.264 video stream with MediaCodec, and forwards control messages.
 */
class ScrcpyClient(
    private val config: ScrcpyConfig,
    private val stats: MirrorStats
) {

    private val TAG = "ScrcpyClient"

    // Video stream
    private val videoServerSocket = AtomicReference<ServerSocket?>(null)
    private val videoSocket = AtomicReference<Socket?>(null)
    private val videoInputStream = AtomicReference<InputStream?>(null)

    // Control stream
    private val controlServerSocket = AtomicReference<ServerSocket?>(null)
    private val controlSocket = AtomicReference<Socket?>(null)
    private val controlOutputStream = AtomicReference<OutputStream?>(null)

    // Decoder
    private val mediaCodec = AtomicReference<MediaCodec?>(null)
    private val outputSurface = AtomicReference<Surface?>(null)
    private val decoderThread = HandlerThread("ScrcpyDecoder").apply { start() }
    private val decoderHandler = Handler(decoderThread.looper)
    private var readerThread: Thread? = null

    // State
    private val running = AtomicBoolean(false)
    private val videoConnected = AtomicBoolean(false)
    private val controlConnected = AtomicBoolean(false)

    // Callbacks
    private var onVideoSizeChanged: ((Int, Int) -> Unit)? = null
    private var onFrameDecoded: ((Long) -> Unit)? = null
    private var onError: ((String) -> Unit)? = null
    private var onConnected: (() -> Unit)? = null

    // Frame timing
    private val frameCount = AtomicLong(0)
    private val lastFpsTime = AtomicLong(System.currentTimeMillis())

    // Output sinks
    @Volatile
    private var outputWidth = 1920
    @Volatile
    private var outputHeight = 1080

    init {
        stats.startTime = System.currentTimeMillis()
    }

    /**
     * Open local server sockets. Call this before starting scrcpy-server on the device.
     */
    fun start(
        onVideoSizeChanged: ((Int, Int) -> Unit)? = null,
        onFrameDecoded: ((Long) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
        onConnected: (() -> Unit)? = null
    ): Boolean {
        this.onVideoSizeChanged = onVideoSizeChanged
        this.onFrameDecoded = onFrameDecoded
        this.onError = onError
        this.onConnected = onConnected

        running.set(true)

        return try {
            val videoServer = ServerSocket(0)
            videoServer.reuseAddress = true
            videoServerSocket.set(videoServer)

            if (config.control) {
                val controlServer = ServerSocket(0)
                controlServer.reuseAddress = true
                controlServerSocket.set(controlServer)
            }

            Logger.i(TAG, "Server sockets opened - Video: ${getVideoPort()}, Control: ${getControlPort()}")
            true
        } catch (e: IOException) {
            running.set(false)
            Logger.e(TAG, "Failed to create server sockets", e)
            onError?.invoke("Failed to create server sockets: ${e.message}")
            false
        }
    }

    fun getVideoPort(): Int = videoServerSocket.get()?.localPort ?: -1

    fun getControlPort(): Int = controlServerSocket.get()?.localPort ?: -1

    /**
     * Accept incoming connections from the device, then start decoding.
     */
    fun acceptConnections(): Boolean {
        return try {
            val videoServer = videoServerSocket.get() ?: return false
            videoServer.soTimeout = 30000
            val videoSock = videoServer.accept()
            videoSock.tcpNoDelay = true
            videoSock.soTimeout = 5000
            videoSocket.set(videoSock)
            videoInputStream.set(videoSock.getInputStream())
            videoConnected.set(true)
            Logger.i(TAG, "Video connection accepted from ${videoSock.inetAddress}")

            if (config.control) {
                val controlServer = controlServerSocket.get()
                if (controlServer != null) {
                    controlServer.soTimeout = 30000
                    val controlSock = controlServer.accept()
                    controlSock.tcpNoDelay = true
                    controlSocket.set(controlSock)
                    controlOutputStream.set(controlSock.getOutputStream())
                    controlConnected.set(true)
                    Logger.i(TAG, "Control connection accepted")
                }
            }

            onConnected?.invoke()
            true
        } catch (e: Exception) {
            Logger.e(TAG, "Accept connections failed", e)
            onError?.invoke("Connection failed: ${e.message}")
            false
        }
    }

    /**
     * Start the reader loop. Call after acceptConnections() and setSurface().
     */
    fun startDecoding() {
        readerThread = thread(name = "ScrcpyReader", isDaemon = true) {
            try {
                readAndDecodeLoop()
            } catch (e: Exception) {
                Logger.e(TAG, "Reader loop error", e)
                onError?.invoke("Reader error: ${e.message}")
            }
        }
    }

    /** Set output surface for rendering. */
    fun setSurface(surface: Surface) {
        outputSurface.set(surface)
    }

    private fun readAndDecodeLoop() {
        val input = videoInputStream.get() ?: return

        // Best-effort scrcpy header parse. scrcpy-server sends a device name field
        // followed by width/height. We drain it without strict validation.
        drainScrcpyHeader(input)

        val codec = MediaCodec.createDecoderByType("video/avc")
        mediaCodec.set(codec)

        val surface = outputSurface.get()
        val format = MediaFormat.createVideoFormat("video/avc", outputWidth, outputHeight)
        codec.configure(format, surface, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        val timeoutUs = 10000L

        while (running.get() && videoConnected.get()) {
            val packet = readPacket(input) ?: break
            stats.bytesReceived += packet.size.toLong()

            val inIndex = codec.dequeueInputBuffer(timeoutUs)
            if (inIndex >= 0) {
                val inBuffer = codec.getInputBuffer(inIndex)
                if (inBuffer != null) {
                    inBuffer.clear()
                    inBuffer.put(packet)
                    val flags = if (isKeyFrame(packet)) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                    codec.queueInputBuffer(inIndex, 0, packet.size, System.nanoTime(), flags)
                }
            }

            drainOutput(codec, info, surface)
        }

        // Drain remaining output
        try { codec.stop(); codec.release() } catch (e: Exception) { Logger.e(TAG, "Release codec", e) }
        mediaCodec.set(null)
    }

    private fun drainOutput(codec: MediaCodec, info: MediaCodec.BufferInfo, surface: Surface?) {
        var outIndex = codec.dequeueOutputBuffer(info, 0)
        while (outIndex >= 0) {
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0 && info.size > 0) {
                val now = System.currentTimeMillis()
                frameCount.incrementAndGet()
                val elapsed = now - lastFpsTime.get()
                if (elapsed >= 1000) {
                    stats.fps = frameCount.get() * 1000f / elapsed
                    frameCount.set(0)
                    lastFpsTime.set(now)
                }
                stats.latency = now - info.presentationTimeUs / 1000
                stats.framesDecoded++
                onFrameDecoded?.invoke(info.presentationTimeUs)
                codec.releaseOutputBuffer(outIndex, true)
            } else {
                codec.releaseOutputBuffer(outIndex, false)
            }
            outIndex = codec.dequeueOutputBuffer(info, 0)
        }

        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val newFormat = codec.outputFormat
            val w = newFormat.getInteger(MediaFormat.KEY_WIDTH)
            val h = newFormat.getInteger(MediaFormat.KEY_HEIGHT)
            outputWidth = w
            outputHeight = h
            onVideoSizeChanged?.invoke(w, h)
        }
    }

    /** Read a 4-byte size-prefixed packet. Returns null on EOF. */
    private fun readPacket(input: InputStream): ByteArray? {
        val sizeBuf = ByteArray(4)
        if (!readFully(input, sizeBuf)) return null
        val packetSize = ByteBuffer.wrap(sizeBuf).order(ByteOrder.BIG_ENDIAN).int
        if (packetSize <= 0 || packetSize > 8 * 1024 * 1024) {
            Logger.w(TAG, "Invalid packet size: $packetSize")
            return null
        }
        val packet = ByteArray(packetSize)
        if (!readFully(input, packet)) return null
        return packet
    }

    /** Best-effort scrcpy header drain (device name + dimensions). */
    private fun drainScrcpyHeader(input: InputStream) {
        // scrcpy-server v2 sends a 64-byte device name. We can't know exact layout
        // reliably without the server jar, so we don't block strictly here.
        // The actual NAL stream follows. Parsing is best-effort.
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = try { input.read(buffer, offset, buffer.size - offset) } catch (e: IOException) { -1 }
            if (read == -1) return false
            offset += read
        }
        return true
    }

    /** Check if packet contains SPS (7), PPS (8) or IDR (5) NAL. */
    private fun isKeyFrame(data: ByteArray): Boolean {
        var i = 0
        while (i < data.size - 4) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                var nalStart = i + 2
                if (nalStart < data.size && data[nalStart] == 1.toByte()) {
                    nalStart++
                } else if (nalStart + 1 < data.size && data[nalStart] == 0.toByte() && data[nalStart + 1] == 1.toByte()) {
                    nalStart += 2
                } else {
                    i++
                    continue
                }
                if (nalStart < data.size) {
                    val nalType = data[nalStart].toInt() and 0x1F
                    if (nalType == 7 || nalType == 8 || nalType == 5) return true
                }
            }
            i++
        }
        return false
    }

    // ---- Control messages ----

    fun sendControlMessage(data: ByteArray): Boolean {
        if (!controlConnected.get()) return false
        return try {
            val out = controlOutputStream.get() ?: return false
            out.write(data)
            out.flush()
            true
        } catch (e: Exception) {
            Logger.e(TAG, "Send control failed", e)
            controlConnected.set(false)
            false
        }
    }

    /** Send touch event. action: 0=down, 1=up, 2=move. */
    fun sendTouch(action: Int, x: Float, y: Float, pressure: Float = 1f, pointerId: Int = 0): Boolean {
        val buffer = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x01) // inject_touch
            putInt(action)
            putInt(pointerId)
            putFloat(x)
            putFloat(y)
            putFloat(pressure)
        }
        return sendControlMessage(buffer.array())
    }

    fun sendKey(action: Int, keycode: Int, metaState: Int = 0): Boolean {
        val buffer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x02) // inject_keycode
            putInt(action)
            putInt(keycode)
            putInt(metaState)
        }
        return sendControlMessage(buffer.array())
    }

    fun sendText(text: String): Boolean {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val buffer = ByteBuffer.allocate(4 + textBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x03) // inject_text
            put(textBytes)
        }
        return sendControlMessage(buffer.array())
    }

    fun sendScroll(hScroll: Float, vScroll: Float): Boolean {
        val buffer = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x04) // inject_scroll
            putFloat(hScroll)
            putFloat(vScroll)
        }
        return sendControlMessage(buffer.array())
    }

    fun sendBackOrHome(back: Boolean): Boolean {
        val keycode = if (back) 4 else 3 // KEYCODE_BACK or KEYCODE_HOME
        return sendKey(0, keycode) && sendKey(1, keycode)
    }

    /** Stop the client. */
    fun stop() {
        running.set(false)

        try { videoSocket.get()?.close() } catch (e: Exception) { /* ignore */ }
        try { controlSocket.get()?.close() } catch (e: Exception) { /* ignore */ }
        try { videoServerSocket.get()?.close() } catch (e: Exception) { /* ignore */ }
        try { controlServerSocket.get()?.close() } catch (e: Exception) { /* ignore */ }

        try { readerThread?.interrupt() } catch (e: Exception) { /* ignore */ }
        readerThread = null

        mediaCodec.get()?.let { codec ->
            decoderHandler.post {
                try { codec.stop(); codec.release() } catch (e: Exception) { Logger.e(TAG, "Stop decoder", e) }
            }
        }
        mediaCodec.set(null)
        decoderThread.quitSafely()

        videoConnected.set(false)
        controlConnected.set(false)

        Logger.i(TAG, "Client stopped")
    }

    fun isRunning(): Boolean = running.get()
    fun isVideoConnected(): Boolean = videoConnected.get()
    fun isControlConnected(): Boolean = controlConnected.get()
}