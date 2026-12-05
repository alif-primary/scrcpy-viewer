package com.example.scrcpyviewer.scrcpy

import android.content.Context
import android.content.res.AssetManager
import com.example.scrcpyviewer.adb.AdbCommandManager
import com.example.scrcpyviewer.model.ScrcpyConfig
import com.example.scrcpyviewer.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Manages the scrcpy-server binary on the target device.
 * Extracts from app assets, pushes via ADB, and launches via app_process.
 */
class ScrcpyServerManager(private val context: Context) {

    private companion object {
        const val SERVER_VERSION = "5.0.1"
        const val SERVER_NAME = "scrcpy-server"
        const val ASSET_NAME = "scrcpy-server"
        const val DEVICE_PATH = "/data/local/tmp/$SERVER_NAME"
        const val MAIN_CLASS = "com.genymobile.scrcpy.Server"
    }

    private val assetManager: AssetManager = context.assets

    /** Server binary path on device. */
    val deviceServerPath: String = DEVICE_PATH

    /** Check if the server JAR is bundled in assets. */
    fun hasServerInAssets(): Boolean {
        return try {
            assetManager.open(ASSET_NAME).use { true }
        } catch (e: IOException) {
            false
        }
    }

    /** Extract server JAR from assets to cache. */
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

    /** Push the scpcy-server JAR to the target device. */
    suspend fun pushServerToDevice(adb: AdbCommandManager, serial: String?): Boolean {
        val serverFile = extractServerToCache() ?: run {
            Logger.e("ScrcpyServerManager", "scrcpy-server not found in assets; add $SERVER_NAME.jar")
            return false
        }
        return try {
            val result = adb.push(serial, serverFile.absolutePath, DEVICE_PATH)
            if (result.success) {
                Logger.i("ScrcpyServerManager", "Server pushed to device at $DEVICE_PATH")
                true
            } else {
                Logger.e("ScrcpyServerManager", "Push failed: ${result.error ?: result.output}")
                false
            }
        } catch (e: Exception) {
            Logger.e("ScrcpyServerManager", "Push server failed", e)
            false
        }
    }

    /** Start scrcpy-server on the target device. */
    suspend fun startServer(
        adb: AdbCommandManager,
        serial: String?,
        config: ScrcpyConfig,
        videoSocket: String,
        controlSocket: String? = null,
        audioSocket: String? = null
    ): Boolean {
        val args = config.toScrcpyArgs().joinToString(" ")
        val controlPart = controlSocket?.let { "control_socket_name=${it.removePrefix("localabstract:")}" } ?: ""
        val videoPart = "video_socket_name=${videoSocket.removePrefix("localabstract:")}"
        val audioPart = audioSocket?.let { "audio_socket_name=${it.removePrefix("localabstract:")}" } ?: ""

        // scrcpy-server expects the server version as its first argument
        val cmd = "CLASSPATH=$DEVICE_PATH app_process / $MAIN_CLASS $SERVER_VERSION " +
            "$args $videoPart $controlPart $audioPart >/dev/null 2>&1 &"

        val result = adb.shell(serial, cmd)
        return result.success
    }

    /** Kill scpcy-server on the device. */
    suspend fun killServer(adb: AdbCommandManager, serial: String?): Boolean {
        return try { adb.shell(serial, "pkill -f $MAIN_CLASS"); true } catch (e: Exception) { false }
    }

    /** Remove the pushed server JAR on the device. */
    suspend fun cleanup(adb: AdbCommandManager, serial: String?): Boolean {
        return try { adb.shell(serial, "rm -f $DEVICE_PATH"); true } catch (e: Exception) { false }
    }
}
