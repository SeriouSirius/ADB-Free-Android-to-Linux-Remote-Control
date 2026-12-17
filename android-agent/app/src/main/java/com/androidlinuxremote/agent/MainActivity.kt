package com.androidlinuxremote.agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.androidlinuxremote.agent.clipboard.ClipboardSyncManager
import com.androidlinuxremote.agent.input.RemoteAccessibilityService
import com.androidlinuxremote.agent.input.RemoteInputMethodService
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import com.androidlinuxremote.agent.service.RemoteControlService
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var accessibilityText: TextView
    private lateinit var imeText: TextView
    private lateinit var ipText: TextView
    private lateinit var toggleButton: Button
    private lateinit var accessibilityButton: Button
    private lateinit var imeSettingsButton: Button
    private lateinit var switchImeButton: Button
    private lateinit var pushClipboardButton: Button

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        requestMediaProjection()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_START
                putExtra(RemoteControlService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(RemoteControlService.EXTRA_RESULT_DATA, result.data)
                putExtra(RemoteControlService.EXTRA_PORT, ProtocolConstants.DEFAULT_TCP_PORT)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            updateUi(running = true)
        } else {
            statusText.text = "Screen capture permission denied."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }

        statusText = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
        }
        accessibilityText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 14, 0, 4)
        }
        imeText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 12)
        }
        ipText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 24)
        }
        toggleButton = Button(this).apply {
            setOnClickListener {
                if (RemoteControlService.isRunning) {
                    stopRemoteService()
                } else {
                    startFlow()
                }
            }
        }
        accessibilityButton = Button(this).apply {
            text = "Open Accessibility Settings"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        imeSettingsButton = Button(this).apply {
            text = "Enable Remote Keyboard (IME)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
        }
        switchImeButton = Button(this).apply {
            text = "Switch Active Keyboard"
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }
        pushClipboardButton = Button(this).apply {
            text = "Push Clipboard to Linux"
            setOnClickListener {
                val pushed = ClipboardSyncManager.readAndPushLocalClipboard(
                    context = this@MainActivity,
                    explicitTrigger = true,
                )
                val msg = when {
                    pushed -> "Clipboard sent to Linux"
                    !ClipboardSyncManager.isConnected() -> "Connect Linux client first"
                    else -> "Clipboard empty or already synced"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(statusText)
        root.addView(accessibilityText)
        root.addView(imeText)
        root.addView(ipText)
        root.addView(toggleButton)
        root.addView(accessibilityButton)
        root.addView(imeSettingsButton)
        root.addView(switchImeButton)
        root.addView(pushClipboardButton)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        updateUi(running = RemoteControlService.isRunning)
    }

    private fun startFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestMediaProjection()
        }
    }

    private fun requestMediaProjection() {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun stopRemoteService() {
        val intent = Intent(this, RemoteControlService::class.java).apply {
            action = RemoteControlService.ACTION_STOP
        }
        startService(intent)
        updateUi(running = false)
    }

    private fun updateUi(running: Boolean) {
        val ips = findLocalIpv4Addresses()
        val ipSummary = if (ips.isEmpty()) {
            "No active IPv4 interface found"
        } else {
            ips.joinToString("\n") { "linux-client --host $it --port ${ProtocolConstants.DEFAULT_TCP_PORT}" }
        }
        ipText.text = ipSummary

        val inputEnabled = RemoteAccessibilityService.instance != null
        accessibilityText.text = if (inputEnabled) {
            "Remote Input (Accessibility): ENABLED"
        } else {
            "Remote Input (Accessibility): DISABLED"
        }

        val imeActive = RemoteInputMethodService.isSelectedAsActiveIme(this)
        imeText.text = if (imeActive) {
            "Auto Clipboard Sync (Remote IME): ACTIVE"
        } else {
            "Auto Clipboard Sync (Remote IME): INACTIVE (Ctrl+C auto-sync still active)"
        }

        if (running) {
            statusText.text = "Remote Server v0.2.5 Running (Port ${ProtocolConstants.DEFAULT_TCP_PORT})"
            toggleButton.text = "Stop Remote Sharing"
        } else {
            statusText.text = "Remote Server v0.2.5 Stopped (ADB-Free)"
            toggleButton.text = "Start Remote Sharing"
        }
    }

    private fun findLocalIpv4Addresses(): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in interfaces.toList()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { out.add(it) }
                    }
                }
            }
        }
        return out
    }
}
