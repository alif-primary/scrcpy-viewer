package com.example.scrcpyviewer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.scrcpyviewer.R
import com.example.scrcpyviewer.adb.AdbCommandManager
import com.example.scrcpyviewer.databinding.ActivityAdbTerminalBinding
import com.example.scrcpyviewer.model.DeviceInfo
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.launch
import java.io.File

class AdbTerminalActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAdbTerminalBinding
    private lateinit var adbManager: AdbCommandManager
    private var currentDevice: DeviceInfo? = null
    private val commandHistory = mutableListOf<String>()
    private var historyIndex = -1
    private val quickActions = listOf(
        QuickAction("devices", "devices"),
        QuickAction("shell pm list packages", "packages"),
        QuickAction("logcat -d", "logcat"),
        QuickAction("screencap /sdcard/screen.png", "screenshot"),
        QuickAction("input keyevent 3", "HOME"),
        QuickAction("input keyevent 4", "BACK"),
        QuickAction("input keyevent 26", "POWER"),
        QuickAction("reboot", "reboot")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAdbTerminalBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adbManager = AdbCommandManager(this)
        currentDevice = intent.getParcelableExtra("device")

        setupToolbar()
        setupOutputRecyclerView()
        setupQuickActions()
        setupInput()
        initializeAdb()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "ADB Terminal - ${currentDevice?.displayName ?: "No Device"}"
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_clear -> { clearOutput(); true }
                R.id.action_history -> { showHistory(); true }
                R.id.action_copy -> { copyOutput(); true }
                R.id.action_save -> { saveLog(); true }
                R.id.action_help -> { showHelpDialog(); true }
                else -> false
            }
        }
    }

    private fun setupOutputRecyclerView() {
        binding.rvOutput.layoutManager = LinearLayoutManager(this)
        binding.rvOutput.adapter = TerminalAdapter()
    }

    private fun setupQuickActions() {
        binding.rvQuickActions.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvQuickActions.adapter = QuickActionAdapter(quickActions) { action ->
            binding.etCommand.setText(action.command)
            binding.etCommand.setSelection(action.command.length)
            executeCommand()
        }
    }

    private fun setupInput() {
        binding.etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                executeCommand()
                true
            } else false
        }

        binding.etCommand.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        navigateHistory(-1)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        navigateHistory(1)
                        true
                    }
                    else -> false
                }
            } else false
        }

        binding.etCommand.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {}
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                binding.btnSend.isEnabled = s?.isNotBlank() == true
            }
        })

        binding.btnSend.setOnClickListener { executeCommand() }
    }

    private fun initializeAdb() {
        lifecycleScope.launch {
            val success = adbManager.initialize()
            if (success) {
                appendOutput("ADB initialized successfully\n", isSystem = true)
                if (currentDevice != null) {
                    appendOutput("Connected to ${currentDevice?.connectionString}\n", isSystem = true)
                    appendOutput("Type 'help' for available commands\n\n", isSystem = true)
                } else {
                    appendOutput("No device selected. Use 'connect <ip:port>' to connect.\n\n", isSystem = true)
                }
            } else {
                appendOutput("Failed to initialize ADB. Make sure ADB is available.\n", isError = true)
                appendOutput("Try installing Termux and running: pkg install android-tools\n\n", isSystem = true)
            }
        }
    }

    private fun executeCommand() {
        val command = binding.etCommand.text.toString().trim()
        if (command.isBlank()) return

        binding.etCommand.text?.clear()
        historyIndex = commandHistory.size
        commandHistory.add(command)

        appendOutput("$ ${command}\n", isCommand = true)

        lifecycleScope.launch {
            val result = when {
                command == "help" -> showHelp()
                command == "clear" -> { clearOutput(); null }
                command == "history" -> { showHistory(); null }
                command == "devices" -> adbManager.devices()
                command.startsWith("connect ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 2) {
                        val target = parts[1].split(":")
                        val ip = target[0]
                        val port = if (target.size > 1) target[1].toIntOrNull() ?: 5555 else 5555
                        adbManager.connect(ip, port)
                    } else {
                        AdbCommandManager.AdbCommandResult(false, "", "Usage: connect <ip:port>")
                    }
                }
                command == "disconnect" -> adbManager.disconnect()
                command.startsWith("pair ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) {
                        val target = parts[1].split(":")
                        val ip = target[0]
                        val port = if (target.size > 1) target[1].toIntOrNull() ?: 5555 else 5555
                        val code = parts[2]
                        adbManager.pair(ip, port, code)
                    } else {
                        AdbCommandManager.AdbCommandResult(false, "", "Usage: pair <ip:port> <code>")
                    }
                }
                command.startsWith("shell ") -> {
                    val shellCmd = command.substring(6)
                    adbManager.shell(currentDevice?.serial, shellCmd)
                }
                command.startsWith("push ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) adbManager.push(currentDevice?.serial, parts[1], parts[2])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: push <local> <remote>")
                }
                command.startsWith("pull ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) adbManager.pull(currentDevice?.serial, parts[1], parts[2])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: pull <remote> <local>")
                }
                command.startsWith("install ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 2) adbManager.install(currentDevice?.serial, parts[1])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: install <apk_path>")
                }
                command.startsWith("uninstall ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 2) adbManager.uninstall(currentDevice?.serial, parts[1])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: uninstall <package>")
                }
                command == "logcat" -> adbManager.logcat(currentDevice?.serial)
                command.startsWith("logcat ") -> {
                    val filter = command.substring(7)
                    adbManager.logcat(currentDevice?.serial, filter)
                }
                command.startsWith("forward ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) adbManager.forward(currentDevice?.serial, parts[1], parts[2])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: forward <local> <remote>")
                }
                command.startsWith("reverse ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) adbManager.reverse(currentDevice?.serial, parts[1], parts[2])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: reverse <remote> <local>")
                }
                command == "info" -> {
                    val info = adbManager.getDeviceInfo(currentDevice?.serial)
                    AdbCommandManager.AdbCommandResult(true, info.toString())
                }
                command.startsWith("screencap ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 2) adbManager.screencap(currentDevice?.serial, parts[1])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: screencap <output_path>")
                }
                command.startsWith("screenrecord ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 2) adbManager.screenrecord(currentDevice?.serial, parts[1])
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: screenrecord <output_path>")
                }
                command.startsWith("input tap ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) adbManager.inputTap(currentDevice?.serial, parts[1].toIntOrNull() ?: 0, parts[2].toIntOrNull() ?: 0)
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: input tap <x> <y>")
                }
                command.startsWith("input swipe ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 5) adbManager.inputSwipe(currentDevice?.serial, parts[1].toIntOrNull() ?: 0, parts[2].toIntOrNull() ?: 0, parts[3].toIntOrNull() ?: 0, parts[4].toIntOrNull() ?: 0)
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: input swipe <x1> <y1> <x2> <y2> [duration]")
                }
                command.startsWith("input keyevent ") -> {
                    val parts = command.split(" ")
                    if (parts.size >= 3) adbManager.inputKeyEvent(currentDevice?.serial, parts[2].toIntOrNull() ?: 0)
                    else AdbCommandManager.AdbCommandResult(false, "", "Usage: input keyevent <keycode>")
                }
                command.startsWith("input text ") -> {
                    val text = command.substring(11)
                    adbManager.inputText(currentDevice?.serial, text)
                }
                command == "reboot" -> adbManager.reboot(currentDevice?.serial)
                command == "reboot bootloader" -> adbManager.reboot(currentDevice?.serial, "bootloader")
                command == "reboot recovery" -> adbManager.reboot(currentDevice?.serial, "recovery")
                command == "root" -> adbManager.root(currentDevice?.serial)
                command == "remount" -> adbManager.remount(currentDevice?.serial)
                command == "dumpsys" -> adbManager.shell(currentDevice?.serial, "dumpsys")
                command.startsWith("dumpsys ") -> {
                    val service = command.substring(8)
                    adbManager.dumpsys(currentDevice?.serial, service)
                }
                else -> {
                    // Try as raw shell command
                    adbManager.shell(currentDevice?.serial, command)
                }
            }

            result?.let { handleResult(it) }
        }
    }

    private fun handleResult(result: AdbCommandManager.AdbCommandResult) {
        if (result.success) {
            if (result.output.isNotBlank()) {
                appendOutput("${result.output}\n")
            } else {
                appendOutput("[Command completed successfully]\n", isSystem = true)
            }
        } else {
            val errorMsg = result.error ?: "Command failed"
            appendOutput("Error: $errorMsg\n", isError = true)
            if (result.output.isNotBlank()) {
                appendOutput("${result.output}\n", isError = true)
            }
        }
        scrollToBottom()
    }

    private fun showHelp(): AdbCommandManager.AdbCommandResult {
        val help = """
            Available commands:
            
            Device Management:
              connect <ip:port>     - Connect to device via WiFi
              disconnect            - Disconnect from device
              devices               - List connected devices
              pair <ip:port> <code> - Pair with pairing code
            
            Shell & Commands:
              shell <command>       - Execute shell command
              <command>             - Execute as shell command (if not recognized)
            
            File Transfer:
              push <local> <remote> - Push file to device
              pull <remote> <local> - Pull file from device
              install <apk>         - Install APK
              uninstall <package>   - Uninstall package
            
            Debugging:
              logcat [filter]       - Show logcat (use 'logcat *:V' for verbose)
              logcat -c             - Clear logcat
              dumpsys <service>     - Dump system service info
            
            Port Forwarding:
              forward <local> <remote>  - Forward local port to device
              reverse <remote> <local>  - Reverse forward device port to local
            
            Input:
              input tap <x> <y>           - Tap at coordinates
              input swipe <x1> <y1> <x2> <y2> [duration] - Swipe
              input keyevent <keycode>    - Send key event
              input text <text>           - Input text
            
            Screen:
              screencap <path>      - Take screenshot
              screenrecord <path>   - Record screen
            
            System:
              info                  - Show device info
              reboot [bootloader|recovery] - Reboot device
              root                  - Restart adbd as root
              remount               - Remount system partition
            
            Terminal:
              help                  - Show this help
              clear                 - Clear terminal
              history               - Show command history
            """.trimIndent()
        
        return AdbCommandManager.AdbCommandResult(true, help)
    }

    private fun appendOutput(text: String, isCommand: Boolean = false, isError: Boolean = false, isSystem: Boolean = false) {
        runOnUiThread {
            val adapter = binding.rvOutput.adapter as TerminalAdapter
            adapter.addLine(TerminalLine(text, isCommand, isError, isSystem))
            binding.rvOutput.scrollToPosition(adapter.itemCount - 1)
        }
    }

    private fun clearOutput() {
        runOnUiThread {
            val adapter = binding.rvOutput.adapter as TerminalAdapter
            adapter.clear()
        }
    }

    private fun scrollToBottom() {
        runOnUiThread {
            binding.rvOutput.scrollToPosition((binding.rvOutput.adapter as TerminalAdapter).itemCount - 1)
        }
    }

    private fun showHistory() {
        if (commandHistory.isEmpty()) {
            appendOutput("No command history\n", isSystem = true)
            return
        }
        
        val historyText = commandHistory.withIndex().map { "${it.index + 1}. ${it.value}" }.joinToString("\n")
        appendOutput("Command History:\n$historyText\n", isSystem = true)
    }

    private fun navigateHistory(direction: Int) {
        if (commandHistory.isEmpty()) return
        
        historyIndex += direction
        historyIndex = historyIndex.coerceIn(0, commandHistory.size)
        
        if (historyIndex < commandHistory.size) {
            binding.etCommand.setText(commandHistory[historyIndex])
            binding.etCommand.setSelection(commandHistory[historyIndex].length)
        } else {
            binding.etCommand.text?.clear()
        }
    }

    private fun copyOutput() {
        val adapter = binding.rvOutput.adapter as TerminalAdapter
        val allText = adapter.lines.map { it.text }.joinToString("")
        
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("ADB Terminal Output", allText)
        clipboard.setPrimaryClip(clip)
        
        Toast.makeText(this, "Output copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun saveLog() {
        val adapter = binding.rvOutput.adapter as TerminalAdapter
        val allText = adapter.lines.map { it.text }.joinToString("")
        
        val fileName = "adb_terminal_${System.currentTimeMillis()}.log"
        val file = File(filesDir, fileName)
        file.writeText(allText)
        
        Toast.makeText(this, "Log saved to $fileName", Toast.LENGTH_SHORT).show()
    }

    private fun showHelpDialog() {
        AlertDialog.Builder(this)
            .setTitle("ADB Terminal Help")
            .setMessage(showHelp().output)
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}

// Data classes
data class QuickAction(val command: String, val label: String)

data class TerminalLine(
    val text: String,
    val isCommand: Boolean = false,
    val isError: Boolean = false,
    val isSystem: Boolean = false
)

// Adapters
class TerminalAdapter : androidx.recyclerview.widget.RecyclerView.Adapter<TerminalAdapter.ViewHolder>() {

    val lines = mutableListOf<TerminalLine>()

    inner class ViewHolder(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val tvLine: android.widget.TextView = view.findViewById(android.R.id.text1)
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(android.R.layout.simple_list_item_1, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val line = lines[position]
        holder.tvLine.text = line.text
        
        when {
            line.isError -> holder.tvLine.setTextColor(android.graphics.Color.parseColor("#FF5252"))
            line.isCommand -> holder.tvLine.setTextColor(android.graphics.Color.parseColor("#FFD600"))
            line.isSystem -> holder.tvLine.setTextColor(android.graphics.Color.parseColor("#4CAF50"))
            else -> holder.tvLine.setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
        }
        
        holder.tvLine.typeface = android.graphics.Typeface.MONOSPACE
        holder.tvLine.textSize = 13f
    }

    override fun getItemCount(): Int = lines.size

    fun addLine(line: TerminalLine) {
        lines.add(line)
        notifyItemInserted(lines.size - 1)
    }

    fun clear() {
        lines.clear()
        notifyDataSetChanged()
    }
}

class QuickActionAdapter(
    private val actions: List<QuickAction>,
    private val onClick: (QuickAction) -> Unit
) : androidx.recyclerview.widget.RecyclerView.Adapter<QuickActionAdapter.ViewHolder>() {

    inner class ViewHolder(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val btn: com.google.android.material.button.MaterialButton = view.findViewById(R.id.btnQuickAction)
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_quick_action, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val action = actions[position]
        holder.btn.text = action.label
        holder.btn.setOnClickListener { onClick(action) }
    }

    override fun getItemCount(): Int = actions.size
}
