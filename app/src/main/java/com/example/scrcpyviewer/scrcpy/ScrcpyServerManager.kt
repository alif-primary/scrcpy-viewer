package com.example.scrcpyviewer.scrcpy

import android.content.Context
import android.content.res.AssetManager
import com.example.scrcpyviewer.adb.AdbConnection
import com.example.scrcpyviewer.adb.AdbStream
import com.example.scrcpyviewer.model.ScrcpyConfig
import com.example.scrcpyviewer.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Manages the scrcpy-server binary on the target device using the integrated
 * ADB client (AdbConnection) - no external adb binary required.
 *
 * The bundled server is scrcpy v5.0.1, whose command line uses
 * `key=value` options (not the old `--flag` style).
 */
class ScrcpyServerManager(private val context: Context) {

    private companion object {
        const val SERVER_VERSION = "5.0.1"
        const val SERVER_NAME = "scrcpy-server"
        const val ASSET_NAME = "scrcpy-server"
        const val DEVICE_PATH = "/data/local/tmp/scrcpy-server"
        const val LOG_PATH = "/data/local/tmp/scrcpy-server.log"
        const val MAIN_CLASS = "com.genymobile.scrcpy.Server"

        /** Abstract socket name used by scrcpy-server when no scid is given. */
        const val SOCKET_NAME = "scrcpy"
    }

    private val assetManager: AssetManager = context.assets

    /** Kept open while the server runs: closing it terminates the shell process. */
    private var serverStream: AdbStream? = null

    val deviceServerPath: String = DEVICE_PATH
    val deviceSocketService: String = "localabstract:$SOCKET_NAME"

    fun hasServerInAssets(): Boolean {
        return try {
            assetManager.open(ASSET_NAME).use { true }
        } catch (e: IOException) {
            false
        }
    }

    fun extractServerToCache(): File? {
        return try {
            val cacheFile = File(context.cacheDir, SERVER_NAME)
            if (cacheFile.exists() && cacheFile.length() > 0) return cacheFile
            assetManager.open(ASSET_NAME).use { input ->
                FileOutputStream(cacheFile).use { output -> input.copyTo(output) }
            }
            cacheFile
        } catch (e: IOException) {
            Logger.e("ScrcpyServerManager", "Failed to extract server", e)
            null
        }
    }

    /** Push scrcpy-server to the target device via the integrated ADB sync service. */
    fun pushServerToDevice(adb: AdbConnection): Boolean {
        val serverFile = extractServerToCache() ?: run {
            Logger.e("ScrcpyServerManager", "scrcpy-server not found in assets; add app/src/main/assets/scrcpy-server")
            return false
        }
        val ok = adb.pushFile(serverFile, DEVICE_PATH, 493)
        if (ok) {
            Logger.i("ScrcpyServerManager", "Server pushed to device at $DEVICE_PATH")
        } else {
            Logger.e("ScrcpyServerManager", "Push failed")
        }
        return ok
    }

    /** scrcpy v5 `max_size` is a single maximum dimension, not WxH. */
    private fun maxSizeForPreset(preset: String): Int = when (preset.lowercase()) {
        "1080p" -> 1920
        "720p" -> 1280
        "480p" -> 854
        else -> 0
    }

    /**
     * Start scrcpy-server on the device.
     *
     * The server listens on the abstract socket `scrcpy` (tunnel_forward) and
     * must be reached through the ADB `localabstract:` service.
     */
    fun startServer(
        adb: AdbConnection,
        config: ScrcpyConfig,
        resolutionPreset: String = "original",
        fps: Int = 60
    ): Boolean {
        val args = mutableListOf<String>()
        args.add(SERVER_VERSION)
        args.add("video=true")
        args.add("audio=false")
        args.add("control=${config.control}")
        args.add("tunnel_forward=true")
        args.add("send_device_meta=true")
        args.add("send_stream_meta=true")
        args.add("send_frame_meta=true")
        args.add("send_dummy_byte=true")
        args.add("cleanup=${config.cleanup}")
        args.add("max_fps=$fps")
        args.add("video_bit_rate=${config.bitrate}")
        val maxSize = maxSizeForPreset(resolutionPreset)
        if (maxSize > 0) args.add("max_size=$maxSize")
        args.add("log_level=info")

        val cmd = "CLASSPATH=$DEVICE_PATH app_process / $MAIN_CLASS ${args.joinToString(" ")} " +
            "> $LOG_PATH 2>&1"

        val stream = adb.startShellProcess(cmd)
        if (stream == null) {
            Logger.e("ScrcpyServerManager", "Failed to start scrcpy server via adb shell")
            return false
        }
        serverStream = stream
        Logger.i("ScrcpyServerManager", "scrcpy server started: ${args.joinToString(" ")}")
        return true
    }

    /**
     * Open a connection to the server's abstract socket, retrying until the
     * server has created it. Each call returns a fresh ADB stream; scrcpy
     * expects video first, then control.
     */
    fun openServerSocket(adb: AdbConnection, attempts: Int = 40, delayMs: Long = 250): AdbStream? {
        repeat(attempts) {
            val stream = adb.openStream(deviceSocketService)
            if (stream != null) return stream
            try {
                Thread.sleep(delayMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        Logger.e("ScrcpyServerManager", "Could not connect to $deviceSocketService")
        return null
    }

    /** Read the server log for diagnostics (best effort). */
    fun readServerLog(adb: AdbConnection): String? = adb.shell("cat $LOG_PATH")

    fun stopServer(adb: AdbConnection) {
        try {
            serverStream?.close()
        } catch (e: Exception) {
            // ignore
        }
        serverStream = null
        try {
            adb.shell("pkill -f $MAIN_CLASS")
        } catch (e: Exception) {
            // ignore
        }
    }

    fun cleanup(adb: AdbConnection) {
        stopServer(adb)
        try {
            adb.shell("rm -f $DEVICE_PATH $LOG_PATH")
        } catch (e: Exception) {
            // ignore
        }
    }
}
