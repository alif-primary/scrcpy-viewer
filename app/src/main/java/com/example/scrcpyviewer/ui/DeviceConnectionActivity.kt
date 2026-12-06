package com.example.scrcpyviewer.ui

import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.scrcpyviewer.R
import com.example.scrcpyviewer.adb.AdbCommandManager
import com.example.scrcpyviewer.databinding.ActivityDeviceConnectionBinding
import com.example.scrcpyviewer.model.DeviceInfo
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pairing screen.
 *
 * Attempts Android 11+ "adb pair" via the bundled/system ADB binary (Option A).
 * Pure-Kotlin TLS+SPAKE2 pairing is not implemented in-app.
 */
class DeviceConnectionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeviceConnectionBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDeviceConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        setupViews()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.pair_device)
    }

    private fun setupViews() {
        binding.btnPair.setOnClickListener { attemptPairing() }
    }

    private fun attemptPairing() {
        val ip = binding.etPairingIp.text.toString().trim()
        val portStr = binding.etPairingPort.text.toString().trim()
        val code = binding.etPairingCode.text.toString().trim()

        if (ip.isBlank()) {
            binding.etPairingIp.error = "Enter the device IP"
            return
        }
        val port = portStr.toIntOrNull()
        if (port == null || port <= 0) {
            binding.etPairingPort.error = "Enter the pairing port shown on the device"
            return
        }
        if (code.isBlank()) {
            binding.etPairingCode.error = "Enter the pairing code"
            return
        }

        binding.btnPair.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val manager = AdbCommandManager(this@DeviceConnectionActivity)
                val initOk = manager.initialize()
                if (!initOk) {
                    return@withContext AdbCommandManager.AdbCommandResult(
                        false,
                        "",
                        "No ADB binary available. Bundle adb at assets/adb/<abi>/adb or install system adb."
                    )
                }
                manager.pair(ip, port, code)
            }

            binding.btnPair.isEnabled = true
            if (result.success) {
                Toast.makeText(
                    this@DeviceConnectionActivity,
                    "Paired successfully. Enter the Wireless debugging IP:port on the main screen to connect.",
                    Toast.LENGTH_LONG
                ).show()
                val device = DeviceInfo(
                    ip = ip,
                    port = port,
                    isConnected = false,
                    isAuthorized = false,
                    isPaired = true,
                    model = "Android device",
                    deviceName = "$ip:$port"
                )
                val intent = Intent().putExtra("device", device)
                setResult(RESULT_OK, intent)
                finish()
            } else {
                val msg = result.error ?: result.output.ifBlank { "Unknown error" }
                Logger.w("DeviceConnectionActivity", "Pairing failed: $msg")
                Toast.makeText(
                    this@DeviceConnectionActivity,
                    "Pairing failed: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
