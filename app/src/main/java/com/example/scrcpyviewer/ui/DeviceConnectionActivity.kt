package com.example.scrcpyviewer.ui

import android.os.Bundle
import android.view.MenuItem
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.scrcpyviewer.R
import com.example.scrcpyviewer.adb.AdbCommandManager
import com.example.scrcpyviewer.databinding.ActivityDeviceConnectionBinding
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.launch

class DeviceConnectionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeviceConnectionBinding
    private lateinit var adbManager: AdbCommandManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDeviceConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adbManager = AdbCommandManager(this)

        setupToolbar()
        setupViews()
        initializeAdb()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.pair_device)
    }

    private fun setupViews() {
        binding.btnPair.setOnClickListener { pairDevice() }
    }

    private fun initializeAdb() {
        lifecycleScope.launch {
            val success = adbManager.initialize()
            if (!success) {
                runOnUiThread {
                    Toast.makeText(this@DeviceConnectionActivity, "ADB not available", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun pairDevice() {
        val ip = binding.etPairingIp.text.toString().trim()
        val portStr = binding.etPairingPort.text.toString().trim()
        val code = binding.etPairingCode.text.toString().trim()

        if (ip.isBlank()) {
            binding.etPairingIp.error = "Enter device IP"
            return
        }
        if (portStr.isBlank()) {
            binding.etPairingPort.error = "Enter pairing port"
            return
        }
        if (code.isBlank()) {
            binding.etPairingCode.error = "Enter pairing code"
            return
        }

        val port = portStr.toIntOrNull() ?: return

        binding.btnPair.isEnabled = false
        binding.btnPair.text = "Pairing..."

        lifecycleScope.launch {
            val result = adbManager.pair(ip, port, code)
            runOnUiThread {
                binding.btnPair.isEnabled = true
                binding.btnPair.text = getString(R.string.pair_device)
                
                if (result.success) {
                    Toast.makeText(this@DeviceConnectionActivity, "Paired successfully!", Toast.LENGTH_LONG).show()
                    finish()
                } else {
                    Toast.makeText(this@DeviceConnectionActivity, "Pairing failed: ${result.error ?: result.output}", Toast.LENGTH_LONG).show()
                }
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