package com.example.scrcpyviewer.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.example.scrcpyviewer.model.MirrorStats
import com.example.scrcpyviewer.model.ScrcpyConfig
import com.example.scrcpyviewer.util.Logger
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Scrcpy client for scrcpy-server v5.
 *
 * Video/control bytes are carried over ADB streams to the server's abstract
 * socket (`localabstract:scrcpy`), so no port forwarding or external adb is
 * needed.
 *
 * Video stream layout (tunnel_forward, send_device_meta/stream_meta/frame_meta):
 *   1 dummy byte (send_dummy_byte)
 *   64-byte device name
 *   4-byte codec id ("h264")
 *   repeated 12-byte header: uint64 pts|flags (BE) + uint32 size (BE), then payload
 * A "session" header has bit 63 set and carries width/height instead of a payload.
 */
class ScrcpyClient(
    private val config: ScrcpyConfig,
    private val stats: MirrorStats
) {

    private companion object {
        const val TAG = "ScrcpyClient"
        const val DEVICE_NAME_LENGTH = 64
        const val CODEC_ID_H264 = 0x68323634       // "h264"
        const val PACKET_FLAG_SESSION = 1L shl 63
        const val PACKET_FLAG_CONFIG = 1L shl 62
        const val PACKET_FLAG_KEY_FRAME = 1L shl 61

        // Control message types (scrcpy v5).
        const val TYPE_INJECT_KEYCODE = 0
        const val TYPE_INJECT_TEXT = 1
        const val TYPE_INJECT_TOUCH_EVENT = 2
        const val TYPE_INJECT_SCROLL_EVENT = 3
        const val TYPE_BACK_OR_SCREEN_ON = 4
        const val TYPE_EXPAND_NOTIFICATION_PANEL = 5
        const val TYPE_EXPAND_SETTINGS_PANEL = 6
        const val TYPE_COLLAPSE_PANELS = 7
        const val TYPE_SET_DISPLAY_POWER = 10
        const val TYPE_ROTATE_DEVICE = 11

        const val KEY_ACTION_DOWN = 0
        const val KEY_ACTION_UP = 1
    }

    private val videoInput = AtomicReference<InputStream?>(null)
    private val controlOutput = AtomicReference<OutputStream?>(null)

    private val mediaCodec = AtomicReference<MediaCodec?>(null)
    private val outputSurface = AtomicReference<Surface?>(null)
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
    @Volatile private var outputWidth = 1920
    @Volatile private var outputHeight = 1080
    @Volatile private var deviceName = "Android"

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

    fun setVideoStream(input: InputStream) {
        videoInput.set(input)
        videoConnected.set(true)
    }

    fun setControlStream(output: OutputStream) {
        controlOutput.set(output)
        controlConnected.set(true)
    }

    fun setSurface(surface: Surface) {
        outputSurface.set(surface)
    }

    fun startDecoding() {
        if (running.getAndSet(true)) return
        readerThread = thread(name = "ScrcpyReader", isDaemon = true) {
            try {
                readAndDecodeLoop()
            } catch (e: Exception) {
                Logger.e(TAG, "Reader loop error", e)
                onError?.invoke("Reader error: ${e.message}")
            } finally {
                running.set(false)
            }
        }
    }

    private fun readAndDecodeLoop() {
        val input = videoInput.get() ?: return

        // --- video stream header ---
        if (!readFully(input, ByteArray(1))) throw IOException("No dummy byte")   // send_dummy_byte
        val nameBytes = ByteArray(DEVICE_NAME_LENGTH)
        if (!readFully(input, nameBytes)) throw IOException("No device name")
        deviceName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000')
        Logger.i(TAG, "Device: $deviceName")

        val codecBytes = ByteArray(4)
        if (!readFully(input, codecBytes)) throw IOException("No codec id")
        val codecId = ByteBuffer.wrap(codecBytes).order(ByteOrder.BIG_ENDIAN).int
        if (codecId == 0 || codecId == 1) {
            throw IOException("Device disabled the video stream (codec id $codecId)")
        }
        if (codecId != CODEC_ID_H264) {
            Logger.w(TAG, "Unexpected codec id 0x${Integer.toHexString(codecId)}; still trying H.264")
        }

        val codec = MediaCodec.createDecoderByType("video/avc")
        mediaCodec.set(codec)
        val format = MediaFormat.createVideoFormat("video/avc", outputWidth, outputHeight)
        codec.configure(format, outputSurface.get(), null, 0)
        codec.start()
        onConnected?.invoke()

        val bufferInfo = MediaCodec.BufferInfo()
        val header = ByteArray(12)

        while (running.get() && videoConnected.get()) {
            if (!readFully(input, header)) break

            val headerBuf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            val ptsAndFlags = headerBuf.long
            val sizeOrWidth = headerBuf.int
            val sizeOrHeight = headerBuf.int

            if (ptsAndFlags and PACKET_FLAG_SESSION != 0L) {
                // Session metadata: width/height, no payload.
                outputWidth = sizeOrWidth
                outputHeight = sizeOrHeight
                onVideoSizeChanged?.invoke(outputWidth, outputHeight)
                continue
            }

            val isConfig = ptsAndFlags and PACKET_FLAG_CONFIG != 0L
            val size = sizeOrWidth
            if (size < 0 || size > 16 * 1024 * 1024) {
                throw IOException("Invalid packet size $size")
            }
            val packet = ByteArray(size)
            if (!readFully(input, packet)) break
            stats.bytesReceived += size.toLong()

            val inIndex = codec.dequeueInputBuffer(10_000L)
            if (inIndex >= 0) {
                val inBuffer = codec.getInputBuffer(inIndex)
                if (inBuffer != null) {
                    inBuffer.clear()
                    inBuffer.put(packet)
                    val presentationTimeUs = if (isConfig) 0L else (ptsAndFlags and 0x1FFFFFFFFFFFFFFFL)
                    val flags = if (isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                    codec.queueInputBuffer(inIndex, 0, size, presentationTimeUs, flags)
                }
            }
            drainOutput(codec, bufferInfo)
        }

        try {
            codec.stop()
            codec.release()
        } catch (e: Exception) {
            Logger.e(TAG, "Release codec", e)
        }
        mediaCodec.set(null)
    }

    private fun drainOutput(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, 0)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val newFormat = codec.outputFormat
                val w = newFormat.getInteger(MediaFormat.KEY_WIDTH)
                val h = newFormat.getInteger(MediaFormat.KEY_HEIGHT)
                outputWidth = w
                outputHeight = h
                onVideoSizeChanged?.invoke(w, h)
                continue
            }
            if (outIndex < 0) return
            if (info.size > 0) {
                val now = System.currentTimeMillis()
                frameCount.incrementAndGet()
                val elapsed = now - lastFpsTime.get()
                if (elapsed >= 1000) {
                    stats.fps = frameCount.get() * 1000f / elapsed
                    frameCount.set(0)
                    lastFpsTime.set(now)
                    stats.bitrate = (stats.bytesReceived * 8000 / elapsed).coerceAtLeast(0)
                }
                stats.latency = now - info.presentationTimeUs / 1000
                stats.framesDecoded++
                onFrameDecoded?.invoke(info.presentationTimeUs)
                codec.releaseOutputBuffer(outIndex, true)
            } else {
                codec.releaseOutputBuffer(outIndex, false)
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = try {
                input.read(buffer, offset, buffer.size - offset)
            } catch (e: IOException) {
                -1
            }
            if (read <= 0) return false
            offset += read
        }
        return true
    }

    fun sendControlMessage(data: ByteArray): Boolean {
        if (!controlConnected.get()) return false
        return try {
            val out = controlOutput.get() ?: return false
            out.write(data)
            out.flush()
            true
        } catch (e: Exception) {
            Logger.e(TAG, "Send control failed", e)
            controlConnected.set(false)
            false
        }
    }

    // ---- control messages (scrcpy v5 layout) ----

    fun sendTouch(
        action: Int,
        x: Float,
        y: Float,
        pressure: Float = 1f,
        pointerId: Int = 0,
        screenWidth: Int = outputWidth,
        screenHeight: Int = outputHeight
    ): Boolean {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(TYPE_INJECT_TOUCH_EVENT.toByte())
            put(action.toByte())
            putLong(pointerId.toLong())
            putInt(x.toInt())
            putInt(y.toInt())
            putShort(screenWidth.coerceIn(0, 65535).toShort())
            putShort(screenHeight.coerceIn(0, 65535).toShort())
            putShort((pressure.coerceIn(0f, 1f) * 65535).toInt().toShort())
            val pressed = action == 0 || action == 2   // DOWN / MOVE
            putInt(if (action == 0) 1 else 0)          // actionButton: BUTTON_PRIMARY on DOWN
            putInt(if (pressed) 1 else 0)              // buttons
        }
        return sendControlMessage(buf.array())
    }

    fun sendKey(action: Int, keycode: Int, repeat: Int = 0, metaState: Int = 0): Boolean {
        val buf = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(TYPE_INJECT_KEYCODE.toByte())
            put(action.toByte())
            putInt(keycode)
            putInt(repeat)
            putInt(metaState)
        }
        return sendControlMessage(buf.array())
    }

    fun sendText(text: String): Boolean {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(5 + textBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(TYPE_INJECT_TEXT.toByte())
            putInt(textBytes.size)   // length is big-endian
            put(textBytes)
        }
        return sendControlMessage(buf.array())
    }

    fun sendScroll(x: Int, y: Int, hScroll: Float, vScroll: Float, screenWidth: Int = outputWidth, screenHeight: Int = outputHeight): Boolean {
        val buf = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(TYPE_INJECT_SCROLL_EVENT.toByte())
            putInt(x)
            putInt(y)
            putShort(screenWidth.coerceIn(0, 65535).toShort())
            putShort(screenHeight.coerceIn(0, 65535).toShort())
            putShort((hScroll.coerceIn(-1f, 1f) * 32767).toInt().toShort())
            putShort((vScroll.coerceIn(-1f, 1f) * 32767).toInt().toShort())
            putInt(0) // buttons
        }
        return sendControlMessage(buf.array())
    }

    fun sendBackOrScreenOn(action: Int): Boolean =
        sendControlMessage(byteArrayOf(TYPE_BACK_OR_SCREEN_ON.toByte(), action.toByte()))

    fun sendBack(): Boolean {
        sendKey(KEY_ACTION_DOWN, 4 /* KEYCODE_BACK */)
        return sendKey(KEY_ACTION_UP, 4)
    }

    fun sendHome(): Boolean {
        sendKey(KEY_ACTION_DOWN, 3 /* KEYCODE_HOME */)
        return sendKey(KEY_ACTION_UP, 3)
    }

    fun sendRotateDevice(): Boolean =
        sendControlMessage(byteArrayOf(TYPE_ROTATE_DEVICE.toByte()))

    fun sendExpandNotificationPanel(): Boolean =
        sendControlMessage(byteArrayOf(TYPE_EXPAND_NOTIFICATION_PANEL.toByte()))

    fun sendExpandSettingsPanel(): Boolean =
        sendControlMessage(byteArrayOf(TYPE_EXPAND_SETTINGS_PANEL.toByte()))

    fun sendCollapsePanels(): Boolean =
        sendControlMessage(byteArrayOf(TYPE_COLLAPSE_PANELS.toByte()))

    fun setDisplayPower(on: Boolean): Boolean =
        sendControlMessage(byteArrayOf(TYPE_SET_DISPLAY_POWER.toByte(), if (on) 1 else 0))

    fun stop() {
        running.set(false)
        videoConnected.set(false)
        controlConnected.set(false)
        try { videoInput.get()?.close() } catch (e: Exception) { /* ignore */ }
        try { controlOutput.get()?.close() } catch (e: Exception) { /* ignore */ }
        try { readerThread?.interrupt() } catch (e: Exception) { /* ignore */ }
        readerThread = null
        mediaCodec.get()?.let { codec ->
            try {
                codec.stop()
                codec.release()
            } catch (e: Exception) {
                Logger.e(TAG, "Stop decoder", e)
            }
        }
        mediaCodec.set(null)
    }

    fun isRunning(): Boolean = running.get()
    fun isVideoConnected(): Boolean = videoConnected.get()
    fun isControlConnected(): Boolean = controlConnected.get()
    fun getDeviceName(): String = deviceName
}
