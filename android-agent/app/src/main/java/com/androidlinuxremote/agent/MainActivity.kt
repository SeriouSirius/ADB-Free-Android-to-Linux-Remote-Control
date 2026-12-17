package com.androidlinuxremote.agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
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
import com.androidlinuxremote.agent.transport.TlsIdentity
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var pairingPinText: TextView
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
                putExtra(RemoteControlService.EXTRA_USE_TLS, true)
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
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 48, 48, 48)
        }

        statusText = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
        }
        pairingPinText = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 8)
        }
        accessibilityText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 4)
        }
        imeText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 12)
        }
        ipText = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 20)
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
        root.addView(pairingPinText)
        root.addView(accessibilityText)
        root.addView(imeText)
        root.addView(ipText)
        root.addView(toggleButton)
        root.addView(accessibilityButton)
        root.addView(imeSettingsButton)
        root.addView(switchImeButton)
        root.addView(pushClipboardButton)

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        handleUsbAccessoryIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbAccessoryIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateUi(running = RemoteControlService.isRunning)
    }

    private fun handleUsbAccessoryIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED && RemoteControlService.isRunning) {
            val svcIntent = Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_ATTACH_USB
            }
            startService(svcIntent)
        }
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
        val certInfo = runCatching { TlsIdentity.getOrCreateCertInfo() }.getOrNull()
        val pin = RemoteControlService.currentPairingPin ?: certInfo?.pairingPin ?: "------"
        val fpShort = (RemoteControlService.currentCertFingerprint ?: certInfo?.fingerprintColon)?.take(23) ?: ""
        pairingPinText.text = "TLS Pairing PIN: $pin\nFP: $fpShort"

        val ips = findLocalIpv4Addresses()
        val ipLines = if (ips.isEmpty()) {
            "No active IPv4 interface (use USB Tethering or USB AOA)"
        } else {
            ips.joinToString("\n") { "linux-client --host $it --pin $pin" }
        }
        val errLine = RemoteControlService.lastError?.let { "\nLast error: $it" } ?: ""
        ipText.text = "Auto-discover: linux-client --pin $pin\n$ipLines$errLine"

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
            "Auto Clipboard Sync (Remote IME): INACTIVE"
        }

        if (running) {
            statusText.text = "Remote Server v0.3.2 Running (TLS + mDNS + USB, Port ${ProtocolConstants.DEFAULT_TCP_PORT})"
            toggleButton.text = "Stop Remote Sharing"
        } else {
            statusText.text = "Remote Server v0.3.2 Stopped (ADB-Free)"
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
