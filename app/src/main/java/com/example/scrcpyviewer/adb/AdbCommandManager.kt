package com.example.scrcpyviewer.adb

import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.Executors

/**
 * ADB Command Manager - executes ADB commands via an ADB binary (bundled or system)
 * Secondary helper; the primary mirroring flow uses the integrated AdbConnection.
 */
class AdbCommandManager(private val context: android.content.Context) {

    private val executor = Executors.newSingleThreadExecutor()
    private var adbBinaryPath: String? = null
    private var useSystemAdb = false

    companion object {
        const val DEFAULT_ADB_PORT = 5555
        /** Asset subdirectory name for architecture-specific ADB binaries. */
        const val ADB_ASSET_DIR = "adb"
    }

    /**
     * Initialize ADB - try to find or extract ADB binary.
     * Should be called once in Application.onCreate().
     */
    suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        // First, try extracting from assets if not already extracted
        if (adbBinaryPath == null) {
            val extracted = extractBundledAdb()
            if (extracted) {
                Logger.i("AdbCommandManager", "Extracted bundled ADB")
            }
        }

        // If still no binary, try system ADB
        if (adbBinaryPath == null) {
            if (isSystemAdbAvailable()) {
                useSystemAdb = true
                adbBinaryPath = "adb"
                Logger.i("AdbCommandManager", "Using system ADB")
                return@withContext true
            }
            Logger.w("AdbCommandManager", "No ADB binary found — pairing and remote commands will be disabled")
            return@withContext false
        }

        true
    }

    /**
     * Extract bundled ADB binary from assets if it exists.
     * Returns true if a binary was found and made executable.
     */
    private suspend fun extractBundledAdb(): Boolean = withContext(Dispatchers.IO) {
        try {
            val assetManager = context.assets
            val targetDir = File(context.filesDir, "adb")
            targetDir.mkdirs()

            // Determine architecture; fallback to arm64-v8a
            val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            val adbAssetPath = "$ADB_ASSET_DIR/$abi/adb"

            // Check if the asset exists
            val assetList = assetManager.list(ADB_ASSET_DIR)
            if (assetList == null || !assetList.contains(abi)) {
                Logger.w("AdbCommandManager", "No ADB asset for ABI: $abi")
                return@withContext false
            }

            val input = assetManager.open(adbAssetPath)
            val outputFile = File(targetDir, "adb")
            outputFile.outputStream().use { output ->
                input.copyTo(output)
            }
            outputFile.setExecutable(true)

            adbBinaryPath = outputFile.absolutePath
            Logger.i("AdbCommandManager", "Extracted bundled ADB to $adbBinaryPath")
            true
        } catch (e: Exception) {
            Logger.e("AdbCommandManager", "Failed to extract bundled ADB", e)
            false
        }
    }

    /**
     * Check if system ADB is available (Termux, Magisk, etc.).
     */
    private fun isSystemAdbAvailable(): Boolean {
        try {
            val process = Runtime.getRuntime().exec(arrayOf("which", "adb"))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val result = reader.readLine()
            process.waitFor()
            return result != null && result.isNotBlank()
        } catch (e: Exception) {
            return false
        }
    }

    /**
     * Execute ADB command with arguments
     */
    suspend fun executeCommand(vararg args: String): AdbCommandResult = withContext(Dispatchers.IO) {
        val adbPath = adbBinaryPath ?: return@withContext AdbCommandResult(false, "", "ADB not initialized")

        val command = buildList { add(adbPath); args.forEach { add(it) } }
        Logger.d("AdbCommandManager", "Executing: ${command.joinToString(" ")}")

        return@withContext try {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                output.append(line).append("\n")
            }

            val exitCode = process.waitFor()
            AdbCommandResult(exitCode == 0, output.toString().trim(), if (exitCode != 0) "Exit code: $exitCode" else null)
        } catch (e: Exception) {
            Logger.e("AdbCommandManager", "Command execution failed", e)
            AdbCommandResult(false, "", e.message ?: "Unknown error")
        }
    }

    /**
     * Execute ADB command with target device serial
     */
    suspend fun executeCommand(serial: String?, vararg args: String): AdbCommandResult {
        val commandArgs = mutableListOf<String>()
        serial?.let { commandArgs += listOf("-s", it) }
        commandArgs += args
        return executeCommand(*commandArgs.toTypedArray())
    }

    // High-level ADB commands

    suspend fun connect(ip: String, port: Int = DEFAULT_ADB_PORT): AdbCommandResult {
        return executeCommand("connect", "$ip:$port")
    }

    suspend fun disconnect(ip: String? = null): AdbCommandResult {
        return if (ip != null) executeCommand("disconnect", ip) else executeCommand("disconnect")
    }

    suspend fun devices(): AdbCommandResult {
        return executeCommand("devices", "-l")
    }

    suspend fun pair(ip: String, port: Int, code: String): AdbCommandResult {
        return executeCommand("pair", "$ip:$port", code)
    }

    suspend fun shell(serial: String?, command: String): AdbCommandResult {
        return executeCommand(serial, "shell", command)
    }

    suspend fun push(serial: String?, local: String, remote: String): AdbCommandResult {
        return executeCommand(serial, "push", local, remote)
    }

    suspend fun pull(serial: String?, remote: String, local: String): AdbCommandResult {
        return executeCommand(serial, "pull", remote, local)
    }

    suspend fun install(serial: String?, apkPath: String, options: List<String> = emptyList()): AdbCommandResult {
        return executeCommand(serial, "install", *options.toTypedArray(), apkPath)
    }

    suspend fun uninstall(serial: String?, packageName: String, keepData: Boolean = false): AdbCommandResult {
        val args = buildList {
            add("uninstall")
            if (keepData) add("-k")
            add(packageName)
        }
        return executeCommand(serial, *args.toTypedArray())
    }

    suspend fun logcat(serial: String?, filter: String? = null): AdbCommandResult {
        val args = mutableListOf("logcat", "-d")
        filter?.let { args += listOf("-s", it) }
        return executeCommand(serial, *args.toTypedArray())
    }

    fun logcatStream(serial: String?, filter: String? = null, onLine: (String) -> Unit): Job {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        return scope.launch {
            try {
                val command = buildList {
                    add(adbBinaryPath!!)
                    serial?.let { add("-s"); add(it) }
                    add("logcat")
                    filter?.let { add("-s"); add(it) }
                }
                val process = ProcessBuilder(command).redirectErrorStream(true).start()
                val reader = BufferedReader(InputStreamReader(process.inputStream))
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    line?.let { onLine(it) }
                }
            } catch (e: Exception) {
                Logger.e("AdbCommandManager", "Logcat stream error", e)
            }
        }
    }

    suspend fun forward(serial: String?, local: String, remote: String): AdbCommandResult {
        return executeCommand(serial, "forward", local, remote)
    }

    suspend fun reverse(serial: String?, remote: String, local: String): AdbCommandResult {
        return executeCommand(serial, "reverse", remote, local)
    }

    suspend fun tcpip(serial: String?, port: Int = 5555): AdbCommandResult {
        return executeCommand(serial, "tcpip", port.toString())
    }

    suspend fun root(serial: String?): AdbCommandResult {
        return executeCommand(serial, "root")
    }

    suspend fun remount(serial: String?): AdbCommandResult {
        return executeCommand(serial, "remount")
    }

    suspend fun reboot(serial: String?, mode: String = ""): AdbCommandResult {
        return executeCommand(serial, "reboot", mode)
    }

    suspend fun getProp(serial: String?, prop: String): AdbCommandResult {
        return executeCommand(serial, "shell", "getprop", prop)
    }

    suspend fun setProp(serial: String?, prop: String, value: String): AdbCommandResult {
        return executeCommand(serial, "shell", "setprop", prop, value)
    }

    suspend fun startActivity(serial: String?, component: String): AdbCommandResult {
        return executeCommand(serial, "shell", "am", "start", "-n", component)
    }

    suspend fun forceStop(serial: String?, packageName: String): AdbCommandResult {
        return executeCommand(serial, "shell", "am", "force-stop", packageName)
    }

    suspend fun inputText(serial: String?, text: String): AdbCommandResult {
        return executeCommand(serial, "shell", "input", "text", text.replace(" ", "%s"))
    }

    suspend fun inputTap(serial: String?, x: Int, y: Int): AdbCommandResult {
        return executeCommand(serial, "shell", "input", "tap", x.toString(), y.toString())
    }

    suspend fun inputSwipe(serial: String?, x1: Int, y1: Int, x2: Int, y2: Int, duration: Int = 300): AdbCommandResult {
        return executeCommand(serial, "shell", "input", "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), duration.toString())
    }

    suspend fun inputKeyEvent(serial: String?, keycode: Int): AdbCommandResult {
        return executeCommand(serial, "shell", "input", "keyevent", keycode.toString())
    }

    suspend fun screencap(serial: String?, outputPath: String): AdbCommandResult {
        return executeCommand(serial, "shell", "screencap", "-p", outputPath)
    }

    suspend fun screenrecord(serial: String?, outputPath: String, options: List<String> = emptyList()): AdbCommandResult {
        return executeCommand(serial, "shell", "screenrecord", *options.toTypedArray(), outputPath)
    }

    suspend fun pmListPackages(serial: String?, flags: String = ""): AdbCommandResult {
        return executeCommand(serial, "shell", "pm", "list", "packages", flags)
    }

    suspend fun pmPath(serial: String?, packageName: String): AdbCommandResult {
        return executeCommand(serial, "shell", "pm", "path", packageName)
    }

    suspend fun dumpsys(serial: String?, service: String): AdbCommandResult {
        return executeCommand(serial, "shell", "dumpsys", service)
    }

    suspend fun getDeviceInfo(serial: String?): DeviceInfoResult {
        val model = getProp(serial, "ro.product.model").output.trim()
        val brand = getProp(serial, "ro.product.brand").output.trim()
        val version = getProp(serial, "ro.build.version.release").output.trim()
        val sdk = getProp(serial, "ro.build.version.sdk").output.trim()
        val serialNum = getProp(serial, "ro.serialno").output.trim()
        val density = shell(serial, "wm density").output.trim()
        val size = shell(serial, "wm size").output.trim()

        return DeviceInfoResult(
            model = if (model.isNotBlank()) model else "Unknown",
            brand = brand,
            androidVersion = version,
            apiLevel = sdk.toIntOrNull() ?: 0,
            serial = serialNum,
            density = density,
            screenSize = size
        )
    }

    data class AdbCommandResult(
        val success: Boolean,
        val output: String,
        val error: String? = null
    )

    data class DeviceInfoResult(
        val model: String,
        val brand: String,
        val androidVersion: String,
        val apiLevel: Int,
        val serial: String,
        val density: String,
        val screenSize: String
    )
}