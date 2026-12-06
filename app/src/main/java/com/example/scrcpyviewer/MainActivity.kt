package com.example.scrcpyviewer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.RadioGroup
import android.widget.Toast
import android.net.wifi.WifiManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.scrcpyviewer.adb.AdbConnection
import com.example.scrcpyviewer.databinding.ActivityMainBinding
import com.example.scrcpyviewer.model.DeviceInfo
import com.example.scrcpyviewer.ui.AdbTerminalActivity
import com.example.scrcpyviewer.ui.DeviceConnectionActivity
import com.example.scrcpyviewer.ui.MirrorActivity
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val pairedDevices = mutableListOf<DeviceInfo>()
    private var isScanning = false
    private var lastAdb: AdbConnection? = null

    private val pairLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val device = result.data?.getParcelableExtra<DeviceInfo>("device")
            if (device != null && device.ip.isNotBlank()) {
                binding.etIpAddress.setText(device.ip)
                // Do not overwrite the connect port with the pairing port.
                Toast.makeText(this, "Pairing complete. Enter the device's Wireless debugging IP:port, then Connect.", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Pairing complete. Enter the device's Wireless debugging IP:port, then Connect.", Toast.LENGTH_LONG).show()
            }
        }
    }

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
        binding.btnConnect.setOnClickListener { connectToDevice() }

        binding.btnPair.setOnClickListener {
            pairLauncher.launch(Intent(this, DeviceConnectionActivity::class.java))
        }

        binding.btnStartMirror.setOnClickListener { startMirroring() }
        binding.btnStopMirror.setOnClickListener { stopMirroring() }

        binding.fabSettings.setOnClickListener { showSettings() }

        binding.mirrorCard.visibility = View.GONE
        binding.pairedDevicesCard.visibility = View.GONE
    }

    private fun initializeAdb() {
        binding.tvConnectionStatus.text = "Disconnected"
        binding.tvConnectionStatus.setTextColor(getColor(R.color.gray_500))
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
            val result = withContext(Dispatchers.IO) { adb.connect() }
            lastAdb = adb
            binding.btnConnect.isEnabled = true
            when (result) {
                AdbConnection.ConnectResult.OK -> {
                    binding.tvConnectionStatus.text = "Connected to $ip:$port"
                    binding.tvConnectionStatus.setTextColor(getColor(R.color.green_500))
                    showMirrorCard()
                    savePairedDevice(ip, port)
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

    private fun startMirroring() {
        val ip = binding.etIpAddress.text.toString().trim()
        val portStr = binding.etPort.text.toString().trim()
        val port = portStr.toIntOrNull() ?: 5555

        if (ip.isBlank()) {
            Toast.makeText(this, "Enter device IP first", Toast.LENGTH_SHORT).show()
            return
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val resolutionPreset = prefs.getString(KEY_RESOLUTION_PRESET, "original") ?: "original"
        val fps = prefs.getInt(KEY_FPS, 60)

        val device = DeviceInfo(
            ip = ip,
            port = port,
            isConnected = true,
            isAuthorized = true
        )

        val intent = Intent(this, MirrorActivity::class.java)
        intent.putExtra("device", device)
        intent.putExtra("resolutionPreset", resolutionPreset)
        intent.putExtra("fps", fps)
        startActivity(intent)
    }

    private fun stopMirroring() {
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
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentRes = prefs.getString(KEY_RESOLUTION_PRESET, "original") ?: "original"
        val currentFps = prefs.getInt(KEY_FPS, 60)

        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val rgResolution = view.findViewById<RadioGroup>(R.id.rgResolution)
        val rgFps = view.findViewById<RadioGroup>(R.id.rgFps)

        when (currentRes) {
            "original" -> rgResolution.check(R.id.rgResOriginal)
            "1080p" -> rgResolution.check(R.id.rgRes1080p)
            "720p" -> rgResolution.check(R.id.rgRes720p)
            "480p" -> rgResolution.check(R.id.rgRes480p)
            else -> rgResolution.check(R.id.rgResOriginal)
        }
        when (currentFps) {
            30 -> rgFps.check(R.id.rgFps30)
            else -> rgFps.check(R.id.rgFps60)
        }

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.settings))
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val res = when (rgResolution.checkedRadioButtonId) {
                    R.id.rgRes1080p -> "1080p"
                    R.id.rgRes720p -> "720p"
                    R.id.rgRes480p -> "480p"
                    else -> "original"
                }
                val fps = when (rgFps.checkedRadioButtonId) {
                    R.id.rgFps30 -> 30
                    else -> 60
                }
                prefs.edit()
                    .putString(KEY_RESOLUTION_PRESET, res)
                    .putInt(KEY_FPS, fps)
                    .apply()
                Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun savePairedDevice(ip: String, port: Int) {
        if (ip.isBlank()) return
        val existing = pairedDevices.indexOfFirst { it.ip == ip && it.port == port }
        val device = DeviceInfo(ip = ip, port = port, isPaired = true, model = "Android Device", deviceName = "$ip:$port")
        if (existing >= 0) pairedDevices[existing] = device else pairedDevices.add(0, device)
        savePairedDevicesToPrefs()
        updatePairedDevicesList()
    }

    private fun loadPairedDevices() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PAIRED_DEVICES, "") ?: ""
        pairedDevices.clear()
        raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
            val parts = entry.split(':')
            val ip = parts.getOrNull(0)?.trim().orEmpty()
            val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 5555
            if (ip.isNotBlank()) {
                pairedDevices.add(DeviceInfo(ip = ip, port = port, isPaired = true, model = "Android Device", deviceName = "$ip:$port"))
            }
        }
        if (pairedDevices.isNotEmpty()) {
            binding.pairedDevicesCard.visibility = View.VISIBLE
            updatePairedDevicesList()
        }
    }

    private fun savePairedDevicesToPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = pairedDevices.joinToString(";") { "${it.ip}:${it.port}" }
        prefs.edit().putString(KEY_PAIRED_DEVICES, raw).apply()
    }

    private fun updatePairedDevicesList() {
        binding.rvPairedDevices.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        binding.rvPairedDevices.adapter = PairedDeviceAdapter(
            pairedDevices,
            onConnect = { device ->
                binding.etIpAddress.setText(device.ip)
                binding.etPort.setText(device.port.toString())
                connectToDevice()
            },
            onRemove = { device ->
                pairedDevices.removeAll { it.ip == device.ip && it.port == device.port }
                savePairedDevicesToPrefs()
                updatePairedDevicesList()
                if (pairedDevices.isEmpty()) {
                    binding.pairedDevicesCard.visibility = View.GONE
                }
            }
        )
        binding.pairedDevicesCard.visibility = if (pairedDevices.isEmpty()) View.GONE else View.VISIBLE
        binding.tvNoPairedDevices.visibility = if (pairedDevices.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_settings -> { showSettings(); true }
            R.id.action_scan -> { scanNetwork(); true }
            R.id.action_terminal -> { openTerminal(); true }
            R.id.action_about -> { showAboutDialog(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun scanNetwork() {
        if (isScanning) return
        isScanning = true
        binding.tvConnectionStatus.text = getString(R.string.scanning)
        binding.tvConnectionStatus.setTextColor(getColor(R.color.orange_500))

        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { scanForAdbDevices() }
            isScanning = false
            if (found != null) {
                binding.tvConnectionStatus.text = "Found device: ${found.ip}:${found.port}"
                binding.tvConnectionStatus.setTextColor(getColor(R.color.green_500))
                binding.etIpAddress.setText(found.ip)
                binding.etPort.setText(found.port.toString())
                Toast.makeText(this@MainActivity, "Device found at ${found.ip}:${found.port}", Toast.LENGTH_SHORT).show()
            } else {
                binding.tvConnectionStatus.text = "Scan complete - no devices found"
                binding.tvConnectionStatus.setTextColor(getColor(R.color.gray_500))
                Toast.makeText(this@MainActivity, "No ADB devices found on local network", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun scanForAdbDevices(): FoundDevice? = coroutineScope {
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wifiManager.connectionInfo?.ipAddress ?: 0
            if (ipInt == 0) return@coroutineScope null

            val a = ipInt and 0xFF
            val b = (ipInt shr 8) and 0xFF
            val c = (ipInt shr 16) and 0xFF
            val prefix = "$a.$b.$c"
            val port = 5555
            val self = "$a.$b.$c.${(ipInt shr 24) and 0xFF}"

            val semaphore = Semaphore(64)
            val jobs = (1..254).map { i ->
                async(Dispatchers.IO) {
                    val candidate = "$prefix.$i"
                    if (candidate == self) return@async null
                    semaphore.withPermit {
                        try {
                            Socket().use { socket -> socket.connect(InetSocketAddress(candidate, port), 350) }
                            FoundDevice(candidate, port)
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
            jobs.awaitAll().firstOrNull { it != null }
        } catch (e: Exception) {
            Logger.w("MainActivity", "Scan failed: ${e.message}")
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
        AlertDialog.Builder(this)
            .setTitle("Scrcpy Viewer")
            .setMessage("Version 1.0.0\n\nAndroid screen mirroring via ADB over WiFi\n\nBuilt with scrcpy protocol")
            .setPositiveButton("OK", null)
            .show()
    }

    companion object {
        private const val PREFS_NAME = "scrcpy_prefs"
        private const val KEY_RESOLUTION_PRESET = "resolutionPreset"
        private const val KEY_FPS = "max_fps"
        private const val KEY_PAIRED_DEVICES = "paired_devices"
    }
}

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
