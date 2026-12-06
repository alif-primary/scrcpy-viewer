package com.example.scrcpyviewer.ui

import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.scrcpyviewer.R
import com.example.scrcpyviewer.adb.AdbConnection
import com.example.scrcpyviewer.databinding.ActivityMirrorBinding
import com.example.scrcpyviewer.model.DeviceInfo
import com.example.scrcpyviewer.model.MirrorStats
import com.example.scrcpyviewer.model.ScrcpyConfig
import com.example.scrcpyviewer.scrcpy.ScrcpyClient
import com.example.scrcpyviewer.scrcpy.ScrcpyServerManager
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MirrorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMirrorBinding
    private lateinit var adb: AdbConnection
    private lateinit var serverManager: ScrcpyServerManager
    private lateinit var scrcpyClient: ScrcpyClient
    private var device: DeviceInfo? = null
    private var config = ScrcpyConfig()
    private val stats = MirrorStats()
    private var isMirroring = false
    private var controlEnabled = true
    private var scaleFactor = 1f
    private var videoWidth = 0
    private var videoHeight = 0
    private var resolutionPreset = "original"
    private var fps = 60
    private var videoAdb: AdbConnection? = null
    private var controlAdb: AdbConnection? = null

    private lateinit var gestureDetector: GestureDetector
    private lateinit var scaleGestureDetector: ScaleGestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMirrorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        device = intent.getParcelableExtra("device")
        resolutionPreset = intent.getStringExtra("resolutionPreset") ?: "original"
        fps = intent.getIntExtra("fps", 60)
        config = ScrcpyConfig(maxFps = fps)
        serverManager = ScrcpyServerManager(this)
        scrcpyClient = ScrcpyClient(config, stats)

        adb = AdbConnection(device?.ip ?: "127.0.0.1", device?.port ?: 5555, context = this)

        setupViews()
        setupGestures()
        startMirroring()
    }

    private fun setupViews() {
        binding.btnDisconnectMirror.setOnClickListener { stopMirroring() }
        binding.btnToggleControl.setOnClickListener { toggleControl() }
        binding.btnRotate.setOnClickListener { rotateScreen() }

        binding.touchOverlay.setOnTouchListener { _, event ->
            if (controlEnabled && isMirroring) handleTouchEvent(event)
            true
        }

        hideSystemUI()
    }

    private fun setupGestures() {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                toggleControlsVisibility()
                return true
            }
        })

        scaleGestureDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleFactor *= detector.scaleFactor
                scaleFactor = scaleFactor.coerceIn(0.5f, 3f)
                return true
            }
        })
    }

    private fun startMirroring() {
        val device = device ?: return
        if (device.ip.isBlank()) {
            Toast.makeText(this, "No device IP", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        isMirroring = true
        binding.topControlBar.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 1. Push + start the server over one ADB transport (kept open:
                //    closing it terminates the server shell process).
                val result = adb.connect()
                when (result) {
                    AdbConnection.ConnectResult.OK -> { /* proceed */ }
                    AdbConnection.ConnectResult.WAITING_USER,
                    AdbConnection.ConnectResult.TIMEOUT,
                    AdbConnection.ConnectResult.CONNECT_ERROR,
                    AdbConnection.ConnectResult.FAILED -> {
                        throw Exception("ADB connect failed: $result - authorize on device and retry")
                    }
                }

                if (!serverManager.pushServerToDevice(adb)) {
                    throw Exception("Failed to push scrcpy server (is /data/local/tmp writable?)")
                }
                if (!serverManager.startServer(adb, config, resolutionPreset, fps)) {
                    throw Exception("Failed to start scrcpy server")
                }

                // 2. scrcpy v5 listens on the abstract socket `scrcpy`; the first
                //    connection is video, the second is control.
                val videoConnection = AdbConnection(device.ip, device.port, context = this@MirrorActivity)
                if (videoConnection.connect() != AdbConnection.ConnectResult.OK) {
                    throw Exception("Video ADB connection failed")
                }
                videoAdb = videoConnection
                val videoStream = serverManager.openServerSocket(videoConnection)
                    ?: throw Exception("scrcpy video socket not available")

                val controlConnection = AdbConnection(device.ip, device.port, context = this@MirrorActivity)
                if (controlConnection.connect() != AdbConnection.ConnectResult.OK) {
                    throw Exception("Control ADB connection failed")
                }
                controlAdb = controlConnection
                val controlStream = serverManager.openServerSocket(controlConnection)
                    ?: throw Exception("scrcpy control socket not available")

                // 3. Decode the H.264 stream and forward input.
                scrcpyClient.setCallbacks(
                    onVideoSizeChanged = { width, height ->
                        runOnUiThread { videoWidth = width; videoHeight = height; updateMirrorInfo() }
                    },
                    onFrameDecoded = { updateStats() },
                    onError = { error ->
                        runOnUiThread { Toast.makeText(this@MirrorActivity, "Error: $error", Toast.LENGTH_LONG).show() }
                    },
                    onConnected = { runOnUiThread { updateMirrorInfo() } }
                )

                scrcpyClient.setVideoStream(videoStream.inputStream)
                scrcpyClient.setControlStream(controlStream.outputStream)
                scrcpyClient.setSurface(binding.surfaceView.holder.surface)
                scrcpyClient.startDecoding()

                startStatsLoop()

            } catch (e: Exception) {
                Logger.e("MirrorActivity", "Mirroring failed", e)
                val log = try {
                    device?.let { serverManager.readServerLog(adb) }
                } catch (ignored: Exception) {
                    null
                }
                runOnUiThread {
                    val detail = log?.takeIf { it.isNotBlank() }?.let { "\n\nServer log:\n${it.takeLast(400)}" } ?: ""
                    Toast.makeText(
                        this@MirrorActivity,
                        "Failed to start mirroring: ${e.message}$detail",
                        Toast.LENGTH_LONG
                    ).show()
                    stopMirroring()
                }
            }
        }
    }

    private fun stopMirroring() {
        if (!isMirroring) return
        isMirroring = false
        scrcpyClient.stop()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                videoAdb?.disconnect()
                controlAdb?.disconnect()
                videoAdb = null
                controlAdb = null
                serverManager.stopServer(adb)
                adb.disconnect()
            } catch (e: Exception) {
                Logger.e("MirrorActivity", "Cleanup failed", e)
            }
        }

        binding.topControlBar.visibility = View.GONE
        binding.statsOverlay.visibility = View.GONE
        finish()
    }

    private fun toggleControl() {
        controlEnabled = !controlEnabled
        binding.btnToggleControl.icon = getDrawable(if (controlEnabled) R.drawable.ic_mouse else R.drawable.ic_mouse_off)
        Toast.makeText(this, if (controlEnabled) "Control enabled" else "Control disabled", Toast.LENGTH_SHORT).show()
    }

    private fun rotateScreen() {
        // Ask the device to rotate (scrcpy control message), instead of rotating
        // only the local SurfaceView.
        scrcpyClient.sendRotateDevice()
    }

    private fun toggleControlsVisibility() {
        val visible = binding.topControlBar.visibility == View.VISIBLE
        binding.topControlBar.visibility = if (visible) View.GONE else View.VISIBLE
        binding.statsOverlay.visibility = if (visible) View.GONE else View.VISIBLE
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        if (!controlEnabled || !isMirroring) return false

        val action = event.actionMasked
        val pointerIndex = event.actionIndex
        val pointerId = event.getPointerId(pointerIndex)
        val x = event.getX(pointerIndex)
        val y = event.getY(pointerIndex)
        val pressure = event.getPressure(pointerIndex)

        val deviceX = (x / binding.surfaceView.width * videoWidth).coerceIn(0f, videoWidth.toFloat())
        val deviceY = (y / binding.surfaceView.height * videoHeight).coerceIn(0f, videoHeight.toFloat())

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                scrcpyClient.sendTouch(0, deviceX, deviceY, pressure, pointerId)
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val px = event.getX(i)
                    val py = event.getY(i)
                    val pId = event.getPointerId(i)
                    val pPressure = event.getPressure(i)
                    val dX = (px / binding.surfaceView.width * videoWidth).coerceIn(0f, videoWidth.toFloat())
                    val dY = (py / binding.surfaceView.height * videoHeight).coerceIn(0f, videoHeight.toFloat())
                    scrcpyClient.sendTouch(2, dX, dY, pPressure, pId)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL ->
                scrcpyClient.sendTouch(1, deviceX, deviceY, pressure, pointerId)
        }
        return true
    }

    private fun updateMirrorInfo() {
        val device = device ?: return
        binding.tvMirrorInfo.text = "Mirroring: ${device.connectionString} | ${videoWidth}x$videoHeight @ ${stats.fps.toInt()}fps"
    }

    private fun updateStats() {
        runOnUiThread {
            binding.tvStats.text = "FPS: ${stats.fps.toInt()} | Bitrate: ${stats.bitrate / 1000} kbps | Latency: ${stats.latency}ms | Frames: ${stats.framesDecoded}"
            binding.statsOverlay.visibility = View.VISIBLE
        }
    }

    private fun startStatsLoop() {
        lifecycleScope.launch {
            while (isMirroring) {
                delay(1000)
                updateStats()
            }
        }
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (controlEnabled && isMirroring) {
            scrcpyClient.sendBackOrScreenOn(0)
        } else {
            stopMirroring()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopMirroring()
    }
}
