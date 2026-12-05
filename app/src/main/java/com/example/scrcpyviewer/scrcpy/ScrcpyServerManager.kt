package com.example.scrcpyviewer.scrcpy

import android.content.Context
import android.content.res.AssetManager
import com.example.scrcpyviewer.adb.AdbConnection
import com.example.scrcpyviewer.model.ScrcpyConfig
import com.example.scrcpyviewer.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.delay

/**
 * Manages the scrcpy-server binary on the target device using the integrated
 * ADB client (AdbConnection) - no external adb binary required.
 */
class ScrcpyServerManager(private val context: Context) {

    private companion object {
        const val SERVER_VERSION = "5.0.1"
        const val SERVER_NAME = "scrcpy-server"
        const val ASSET_NAME = "scrcpy-server"
        const val DEVICE_PATH = "/data/local/tmp/scrcpy-server"
        const val MAIN_CLASS = "com.genymobile.scrcpy.Server"
    }

    private val assetManager: AssetManager = context.assets

    val deviceServerPath: String = DEVICE_PATH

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
    suspend fun pushServerToDevice(adb: AdbConnection): Boolean {
        val serverFile = extractServerToCache() ?: run {
            Logger.e("ScrcpyServerManager", "scrcpy-server not found in assets; add app/src/main/assets/scrcpy-server")
            return false
        }
        return try {
            if (adb.pushFile(serverFile, DEVICE_PATH, 493)) {
                Logger.i("ScrcpyServerManager", "Server pushed to device at $DEVICE_PATH")
                true
            } else {
                Logger.e("ScrcpyServerManager", "Push failed")
                false
            }
        } catch (e: Exception) {
            Logger.e("ScrcpyServerManager", "Push server failed", e)
            false
        }
    }

    suspend fun startServer(
        adb: AdbConnection,
        config: ScrcpyConfig,
        videoPort: Int,
        controlPort: Int,
        resolutionPreset: String = "original",
        fps: Int = 60
    ): Boolean {
        val args = mutableListOf<String>()
        if (config.bitrate > 0) { args.add("-b"); args.add(config.bitrate.toString()) }
        args.add("--max-fps")
        args.add(fps.toString())

        val (w, h) = when (resolutionPreset.lowercase()) {
            "1080p" -> 1920 to 1080
            "720p" -> 1280 to 720
            "480p" -> 854 to 480
            else -> 0 to 0
        }
        if (w > 0 && h > 0) {
            args.add("--max-size")
            args.add("${w}x${h}")
        }

        args.add("--video-socket=tcp:$videoPort")
        args.add("--control-socket=tcp:$controlPort")

        val cmd = "CLASSPATH=$DEVICE_PATH app_process / $MAIN_CLASS ${args.joinToString(" ")} >/dev/null 2>&1"

        if (!adb.startShellProcess(cmd)) {
            Logger.e("ScrcpyServerManager", "Failed to start scrcpy server via adb shell")
            return false
        }

        // scrcpy-server runs in foreground; give it time to bind the TCP ports
        delay(3000)
        return true
    }

    suspend fun killServer(adb: AdbConnection): Boolean {
        return try {
            adb.shell("pkill -f $MAIN_CLASS")
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun cleanup(adb: AdbConnection): Boolean {
        return try {
            adb.shell("rm -f $DEVICE_PATH")
            true
        } catch (e: Exception) {
            false
        }
    }
}
