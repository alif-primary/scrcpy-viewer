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
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Scrcpy Client - connects to the scrcpy-server running on the target device
 * (video over TCP `tcp:<port>`, control over TCP) and decodes the H.264 stream
 * with MediaCodec, forwarding control messages back.
 */
class ScrcpyClient(
    private val config: ScrcpyConfig,
    private val stats: MirrorStats
) {

    private val TAG = "ScrcpyClient"

    private val videoSocket = AtomicReference<Socket?>(null)
    private val controlSocket = AtomicReference<Socket?>(null)
    private val videoInputStream = AtomicReference<InputStream?>(null)
    private val controlOutputStream = AtomicReference<OutputStream?>(null)

    private val mediaCodec = AtomicReference<MediaCodec?>(null)
    private val outputSurface = AtomicReference<Surface?>(null)
    private val decoderThread = HandlerThread("ScrcpyDecoder").apply { start() }
    private val decoderHandler = Handler(decoderThread.looper)
    private var readerThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val videoConnected = AtomicBoolean(false)
    private val controlConnected = AtomicBoolean(false)

    private var onVideoSizeChanged: ((Int, Int) -> Unit)? = null
    private var onFrameDecoded: ((Long) -> Unit)? = null
    private var onError: ((String) -> Unit)? = null
    private var onConnected: (() -> Unit)? = null

    private val frameCount = AtomicLong(0)
    private val lastFpsTime = AtomicLong(System.currentTimeMillis())
    private var outputWidth = 1920
    private var outputHeight = 1080

    fun setCallbacks(
        onVideoSizeChanged: ((Int, Int) -> Unit)? = null,
        onFrameDecoded: ((Long) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
        onConnected: (() -> Unit)? = null
    ) {
        this.onVideoSizeChanged = onVideoSizeChanged
        this.onFrameDecoded = onFrameDecoded
        this.onError = onError
        this.onConnected = onConnected
    }

    fun connectVideo(host: String, port: Int): Boolean {
        return try {
            val sock = Socket(host, port)
            sock.tcpNoDelay = true
            sock.soTimeout = 15000
            videoSocket.set(sock)
            videoInputStream.set(sock.getInputStream())
            videoConnected.set(true)
            Logger.i(TAG, "Video connected to $host:$port")
            true
        } catch (e: Exception) {
            Logger.e(TAG, "Video connect failed", e)
            videoConnected.set(false)
            onError?.invoke("Video connect failed: ${e.message}")
            false
        }
    }

    fun connectControl(host: String, port: Int): Boolean {
        return try {
            val sock = Socket(host, port)
            sock.tcpNoDelay = true
            sock.soTimeout = 15000
            controlSocket.set(sock)
            controlOutputStream.set(sock.getOutputStream())
            controlConnected.set(true)
            Logger.i(TAG, "Control connected to $host:$port")
            true
        } catch (e: Exception) {
            Logger.e(TAG, "Control connect failed", e)
            controlConnected.set(false)
            onError?.invoke("Control connect failed: ${e.message}")
            false
        }
    }

    fun setSurface(surface: Surface) {
        outputSurface.set(surface)
    }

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

    private fun readAndDecodeLoop() {
        val input = videoInputStream.get() ?: return

        val codec = MediaCodec.createDecoderByType("video/avc")
        mediaCodec.set(codec)
        codec.configure(
            MediaFormat.createVideoFormat("video/avc", outputWidth, outputHeight),
            outputSurface.get(),
            null,
            0
        )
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
            drainOutput(codec, info, outputSurface.get())
        }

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

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = try { input.read(buffer, offset, buffer.size - offset) } catch (e: IOException) { -1 }
            if (read == -1) return false
            offset += read
        }
        return true
    }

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

    fun sendTouch(action: Int, x: Float, y: Float, pressure: Float = 1f, pointerId: Int = 0): Boolean {
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x01) // inject_touch
            putInt(action)
            putInt(pointerId)
            putFloat(x)
            putFloat(y)
            putFloat(pressure)
        }
        return sendControlMessage(buf.array())
    }

    fun sendKey(action: Int, keycode: Int, metaState: Int = 0): Boolean =
        sendControlMessage(controlBuffer(0x02, action, keycode, intArrayOf(metaState, keycode)))

    fun sendText(text: String): Boolean {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(4 + textBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x03)
            put(textBytes)
        }
        return sendControlMessage(buf.array())
    }

    fun sendScroll(hScroll: Float, vScroll: Float): Boolean {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x04)
            putFloat(hScroll)
            putFloat(vScroll)
        }
        return sendControlMessage(buf.array())
    }

    fun sendBackOrHome(back: Boolean): Boolean {
        val keycode = if (back) 4 else 3
        sendKey(0, keycode)
        sendKey(1, keycode)
        return true
    }

    private fun controlBuffer(type: Int, action: Int, arg2: Int, extra: IntArray): ByteArray {
        val buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(type)
            putInt(action)
            putInt(arg2)
            for (v in extra) putInt(v)
        }
        return buf.array()
    }

    fun stop() {
        running.set(false)
        try { videoSocket.get()?.close() } catch (e: Exception) { /* ignore */ }
        try { controlSocket.get()?.close() } catch (e: Exception) { /* ignore */ }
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
    }

    fun isRunning(): Boolean = running.get()
    fun isVideoConnected(): Boolean = videoConnected.get()
    fun isControlConnected(): Boolean = controlConnected.get()
}
