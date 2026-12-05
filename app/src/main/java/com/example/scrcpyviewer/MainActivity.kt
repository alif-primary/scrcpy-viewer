package com.example.scrcpyviewer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import android.net.wifi.WifiManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.scrcpyviewer.adb.AdbConnection
import com.example.scrcpyviewer.databinding.ActivityMainBinding
import com.example.scrcpyviewer.model.DeviceInfo
import com.example.scrcpyviewer.ui.AdbTerminalActivity
import com.example.scrcpyviewer.ui.DeviceConnectionActivity
import com.example.scrcpyviewer.ui.MirrorActivity
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val pairedDevices = mutableListOf<DeviceInfo>()
    private var isScanning = false
    private lateinit var lastAdb: AdbConnection

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        setupViews()
        initializeAdb()
        loadPairedDevices()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(true)
    }

    private fun setupViews() {
        // Connect button
        binding.btnConnect.setOnClickListener { connectToDevice() }
        
        // Pair button
        binding.btnPair.setOnClickListener { 
            val intent = Intent(this, DeviceConnectionActivity::class.java)
            startActivity(intent)
        }
        
        // Mirror buttons
        binding.btnStartMirror.setOnClickListener { startMirroring() }
        binding.btnStopMirror.setOnClickListener { stopMirroring() }
        
        // FAB Settings
        binding.fabSettings.setOnClickListener { showSettings() }
        
        // Initially hide mirror card and paired devices card
        binding.mirrorCard.visibility = View.GONE
        binding.pairedDevicesCard.visibility = View.GONE
    }

    private fun initializeAdb() {
        // Integrated ADB client is used throughout the app; no external adb binary required.
        runOnUiThread {
            binding.tvConnectionStatus.text = "Disconnected"
            binding.tvConnectionStatus.setTextColor(getColor(R.color.gray_500))
        }
    }

    private fun connectToDevice() {
        val ip = binding.etIpAddress.text.toString().trim()
        val portStr = binding.etPort.text.toString().trim()
        val port = portStr.toIntOrNull() ?: 5555

        if (ip.isBlank()) {
            binding.etIpAddress.error = "Enter IP address"
            return
        }

        binding.btnConnect.isEnabled = false
        binding.tvConnectionStatus.text = "Connecting..."
        binding.tvConnectionStatus.setTextColor(getColor(R.color.orange_500))

        lifecycleScope.launch {
            val adb = AdbConnection(ip, port, context = this@MainActivity)
            val result = adb.connect()
            lastAdb = adb
            runOnUiThread {
                binding.btnConnect.isEnabled = true
                when (result) {
                    AdbConnection.ConnectResult.OK -> {
                        binding.tvConnectionStatus.text = "Connected to $ip:$port"
                        binding.tvConnectionStatus.setTextColor(getColor(R.color.green_500))
                        showMirrorCard()
                        Toast.makeText(this@MainActivity, "Connected successfully", Toast.LENGTH_SHORT).show()
                    }
                    AdbConnection.ConnectResult.WAITING_USER -> {
                        binding.tvConnectionStatus.text = "Tap 'Allow' on your device, then retry"
                        binding.tvConnectionStatus.setTextColor(getColor(R.color.orange_500))
                        Toast.makeText(this@MainActivity, "Authorize the device when prompted", Toast.LENGTH_LONG).show()
                    }
                    AdbConnection.ConnectResult.TIMEOUT -> {
                        binding.tvConnectionStatus.text = "Handshake timed out - retry"
                        binding.tvConnectionStatus.setTextColor(getColor(R.color.red_500))
                        Toast.makeText(this@MainActivity, "Connection timed out", Toast.LENGTH_LONG).show()
                    }
                    AdbConnection.ConnectResult.CONNECT_ERROR -> {
                        binding.tvConnectionStatus.text = "Cannot reach $ip:$port"
                        binding.tvConnectionStatus.setTextColor(getColor(R.color.red_500))
                        Toast.makeText(this@MainActivity, "Cannot reach device", Toast.LENGTH_LONG).show()
                    }
                    AdbConnection.ConnectResult.FAILED -> {
                        binding.tvConnectionStatus.text = "Connection failed - check device wireless debugging"
                        binding.tvConnectionStatus.setTextColor(getColor(R.color.red_500))
                        Toast.makeText(this@MainActivity, "Failed to connect", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun startMirroring() {
        val ip = binding.etIpAddress.text.toString().trim()
        val portStr = binding.etPort.text.toString().trim()
        val port = portStr.toIntOrNull() ?: 5555

        if (ip.isBlank()) return

        val device = DeviceInfo(
            ip = ip,
            port = port,
            isConnected = true,
            isAuthorized = true
        )

        val intent = Intent(this, MirrorActivity::class.java)
        intent.putExtra("device", device)
        startActivity(intent)
    }

    private fun stopMirroring() {
        // Stop mirroring service
        Toast.makeText(this, "Mirroring stopped", Toast.LENGTH_SHORT).show()
        binding.tvMirrorStatus.text = getString(R.string.mirroring_stopped)
        binding.tvMirrorStatus.setTextColor(getColor(R.color.gray_500))
        binding.btnStartMirror.visibility = View.VISIBLE
        binding.btnStopMirror.visibility = View.GONE
    }

    private fun showMirrorCard() {
        binding.mirrorCard.visibility = View.VISIBLE
        binding.btnStartMirror.visibility = View.VISIBLE
        binding.btnStopMirror.visibility = View.GONE
        binding.tvMirrorStatus.text = getString(R.string.mirroring_stopped)
    }

    private fun showSettings() {
        // TODO: Show settings dialog
        Toast.makeText(this, "Settings coming soon", Toast.LENGTH_SHORT).show()
    }

    private fun savePairedDevice(ip: String, port: Int) {
        val device = DeviceInfo(
            ip = ip,
            port = port,
            isPaired = true,
            model = "Android Device",
            deviceName = "$ip:$port"
        )
        
        // Check if already exists
        if (!pairedDevices.any { it.ip == ip && it.port == port }) {
            pairedDevices.add(0, device)
            savePairedDevicesToPrefs()
            updatePairedDevicesList()
        }
    }

    private fun loadPairedDevices() {
        // TODO: Load from SharedPreferences
        if (pairedDevices.isNotEmpty()) {
            binding.pairedDevicesCard.visibility = View.VISIBLE
            updatePairedDevicesList()
        }
    }

    private fun savePairedDevicesToPrefs() {
        // TODO: Save to SharedPreferences
    }

    private fun updatePairedDevicesList() {
        binding.rvPairedDevices.adapter = PairedDeviceAdapter(
            pairedDevices,
            onConnect = { device ->
                binding.etIpAddress.setText(device.ip)
                binding.etPort.setText(device.port.toString())
                connectToDevice()
            },
            onRemove = { device ->
                pairedDevices.remove(device)
                savePairedDevicesToPrefs()
                updatePairedDevicesList()
                if (pairedDevices.isEmpty()) {
                    binding.pairedDevicesCard.visibility = View.GONE
                }
            }
        )
        
        binding.tvNoPairedDevices.visibility = if (pairedDevices.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_settings -> {
                showSettings()
                true
            }
            R.id.action_scan -> {
                scanNetwork()
                true
            }
            R.id.action_terminal -> {
                openTerminal()
                true
            }
            R.id.action_about -> {
                showAboutDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun scanNetwork() {
        if (isScanning) return
        isScanning = true
        binding.tvConnectionStatus.text = getString(R.string.scanning)
        binding.tvConnectionStatus.setTextColor(getColor(R.color.orange_500))

        lifecycleScope.launch {
            val found = scanForAdbDevices()
            runOnUiThread {
                isScanning = false
                if (found != null) {
                    binding.tvConnectionStatus.text = "Found device: ${found.ip}:${found.port}"
                    binding.tvConnectionStatus.setTextColor(getColor(R.color.green_500))
                    Toast.makeText(this@MainActivity, "Device found at ${found.ip}:${found.port}", Toast.LENGTH_SHORT).show()
                } else {
                    binding.tvConnectionStatus.text = "Scan complete - no devices found"
                    binding.tvConnectionStatus.setTextColor(getColor(R.color.gray_500))
                    Toast.makeText(this@MainActivity, "No new scrcpy devices found", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun scanForAdbDevices(): FoundDevice? {
        return try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipInt = wifiManager.connectionInfo?.ipAddress ?: 0
            if (ipInt == 0) return null

            val ipBytes = byteArrayOf(
                ((ipInt shr 24) and 0xFF).toByte(),
                ((ipInt shr 16) and 0xFF).toByte(),
                ((ipInt shr 8) and 0xFF).toByte(),
                (ipInt and 0xFF).toByte()
            )
            val prefix = "${ipBytes[0].toInt() and 0xFF}.${ipBytes[1].toInt() and 0xFF}.${ipBytes[2].toInt() and 0xFF}"
            val port = 5555

            for (i in 1..254) {
                val candidate = "$prefix.$i"
                if (candidate == "0.0.0.0") continue
                try {
                    val socket = Socket()
                    socket.connect(InetSocketAddress(candidate, port), 1500)
                    socket.close()
                    return FoundDevice(candidate, port)
                } catch (e: Exception) {
                    // host not reachable / closed port - keep scanning
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    private data class FoundDevice(val ip: String, val port: Int)

    private fun openTerminal() {
        val device = DeviceInfo(
            ip = binding.etIpAddress.text.toString().trim(),
            port = binding.etPort.text.toString().trim().toIntOrNull() ?: 5555,
            isConnected = binding.tvConnectionStatus.text.toString().contains("Connected"),
            isAuthorized = binding.tvConnectionStatus.text.toString().contains("Connected")
        )
        
        val intent = Intent(this, AdbTerminalActivity::class.java)
        intent.putExtra("device", device)
        startActivity(intent)
    }

    private fun showAboutDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Scrcpy Viewer")
            .setMessage("Version 1.0.0\n\nAndroid screen mirroring via ADB over WiFi\n\nBuilt with scrcpy protocol")
            .setPositiveButton("OK", null)
            .show()
    }
}

// Simple adapter for paired devices
class PairedDeviceAdapter(
    private val devices: List<DeviceInfo>,
    private val onConnect: (DeviceInfo) -> Unit,
    private val onRemove: (DeviceInfo) -> Unit
) : androidx.recyclerview.widget.RecyclerView.Adapter<PairedDeviceAdapter.ViewHolder>() {

    inner class ViewHolder(view: android.view.View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val tvName: android.widget.TextView = view.findViewById(R.id.tvDeviceName)
        val tvAddress: android.widget.TextView = view.findViewById(R.id.tvDeviceAddress)
        val btnConnect: com.google.android.material.button.MaterialButton = view.findViewById(R.id.btnConnectDevice)
        val btnRemove: com.google.android.material.button.MaterialButton = view.findViewById(R.id.btnRemoveDevice)
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): ViewHolder {
        val view = android.view.LayoutInflater.from(parent.context)
            .inflate(R.layout.item_paired_device, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val device = devices[position]
        holder.tvName.text = device.displayName
        holder.tvAddress.text = device.connectionString
        holder.btnConnect.setOnClickListener { onConnect(device) }
        holder.btnRemove.setOnClickListener { onRemove(device) }
    }

    override fun getItemCount(): Int = devices.size
}