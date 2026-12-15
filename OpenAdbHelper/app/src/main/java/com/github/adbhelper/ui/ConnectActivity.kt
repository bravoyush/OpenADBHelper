package com.github.adbhelper.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.adbhelper.R
import com.github.adbhelper.databinding.ActivityConnectBinding
import com.github.adbhelper.engine.AdbDiscovery
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.QrPairingManager
import com.github.adbhelper.engine.UsbAdbEngine
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ConnectActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConnectBinding
    private lateinit var recentAdapter: RecentDevicesAdapter
    private val deviceList = mutableListOf<DeviceEntry>()
    private var adbDiscovery: AdbDiscovery? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        com.github.adbhelper.engine.ThemeManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        binding = ActivityConnectBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnThemeSettings.setOnClickListener {
            com.github.adbhelper.engine.ThemeManager.showThemeDialog(this)
        }

        val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
        val lastIp = prefs.getString("last_ip", "192.168.1.4:5555")
        binding.etIpAddress.setText(lastIp)

        // Setup Discovered & Recent Devices RecyclerView
        recentAdapter = RecentDevicesAdapter(
            devices = deviceList,
            onConnectClick = { entry ->
                binding.etIpAddress.setText(entry.address)
                connectDevice(entry.address, entry.name)
            },
            onRemoveClick = { entry ->
                removeSavedDevice(entry)
            }
        )
        binding.rvRecentDevices.layoutManager = LinearLayoutManager(this)
        binding.rvRecentDevices.adapter = recentAdapter

        loadSavedDevices()

        binding.btnConnect.setOnClickListener {
            val ipPort = binding.etIpAddress.text?.toString()?.trim() ?: ""
            if (ipPort.isEmpty()) {
                Toast.makeText(this, "Please enter IP:Port", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            connectDevice(ipPort)
        }

        binding.btnPairQr.setOnClickListener {
            showQrDisplayDialog()
        }

        binding.btnPairDialog.setOnClickListener {
            showPairDialog()
        }

        binding.btnConnectUsb.setOnClickListener {
            connectUsbDevice()
        }

        // Initialize mDNS device discovery for active wireless debugging ports
        adbDiscovery = AdbDiscovery(this) { discoveredEntry ->
            addDiscoveredDevice(discoveredEntry)
        }
    }

    private val usbReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshUsbButton()
        }
    }

    override fun onStart() {
        super.onStart()
        adbDiscovery?.start()
        val filter = android.content.IntentFilter().apply {
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
        refreshUsbButton()
    }

    override fun onStop() {
        super.onStop()
        adbDiscovery?.stop()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        refreshUsbButton()
        refreshActiveConnections()
    }

    private fun refreshActiveConnections() {
        lifecycleScope.launch {
            val devices = AdbEngine.getDeviceList()
            if (isFinishing || isDestroyed) return@launch
            binding.llActiveConnectionsContainer.removeAllViews()
            if (devices.isEmpty()) {
                binding.llActiveConnectionsSection.visibility = android.view.View.GONE
                return@launch
            }
            binding.llActiveConnectionsSection.visibility = android.view.View.VISIBLE

            val dp = resources.displayMetrics.density
            fun dpPx(v: Int) = (v * dp).toInt()

            val surfaceColor = androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.surface_dark)
            val dividerColor = androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.divider)
            val textPrimary = androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.text_primary)
            val accentPrimary = com.github.adbhelper.engine.ThemeManager.resolveColorAttr(
                this@ConnectActivity,
                com.google.android.material.R.attr.colorPrimary,
                androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.primary)
            )

            for (target in devices) {
                val card = MaterialCardView(this@ConnectActivity).apply {
                    setCardBackgroundColor(surfaceColor)
                    radius = 12 * dp
                    strokeWidth = (1.5f * dp).toInt()
                    strokeColor = if (target == AdbEngine.currentTarget) accentPrimary else dividerColor
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dpPx(8) }
                }

                val row = LinearLayout(this@ConnectActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dpPx(12), dpPx(10), dpPx(12), dpPx(10))
                }

                val connLabel = if (target == "usb") "USB-C" else target
                val cachedName = AdbEngine.getCachedDeviceName(target)
                val tvTitle = TextView(this@ConnectActivity).apply {
                    text = if (cachedName != null) "$cachedName ($connLabel)" else "Connected ($connLabel)"
                    textSize = 14f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(textPrimary)
                }
                row.addView(tvTitle)

                if (cachedName == null) {
                    lifecycleScope.launch {
                        val name = AdbEngine.getDeviceDisplayName(target)
                        if (!isFinishing && !isDestroyed) {
                            tvTitle.text = "$name ($connLabel)"
                        }
                    }
                }

                val btnRow = LinearLayout(this@ConnectActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dpPx(8), 0, 0)
                }

                val btnOpen = com.google.android.material.button.MaterialButton(
                    this@ConnectActivity,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = "Open"
                    textSize = 12f
                    isAllCaps = false
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dpPx(6)
                    }
                    setOnClickListener {
                        AdbEngine.currentTarget = target
                        val intent = Intent(this@ConnectActivity, MainActivity::class.java)
                        intent.putExtra("TARGET", target)
                        startActivity(intent)
                    }
                }

                val btnStream = com.google.android.material.button.MaterialButton(this@ConnectActivity).apply {
                    text = "Stream"
                    textSize = 12f
                    isAllCaps = false
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dpPx(6)
                    }
                    setOnClickListener {
                        AdbEngine.currentTarget = target
                        val intent = Intent(this@ConnectActivity, RemoteActivity::class.java)
                        intent.putExtra("TARGET", target)
                        startActivity(intent)
                    }
                }

                val btnDisc = com.google.android.material.button.MaterialButton(
                    this@ConnectActivity,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = "Drop"
                    textSize = 12f
                    isAllCaps = false
                    setTextColor(Color.parseColor("#FF5252"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setOnClickListener {
                        lifecycleScope.launch {
                            AdbEngine.disconnect(target)
                            refreshActiveConnections()
                        }
                    }
                }

                btnRow.addView(btnOpen)
                btnRow.addView(btnStream)
                btnRow.addView(btnDisc)
                row.addView(btnRow)
                card.addView(row)
                binding.llActiveConnectionsContainer.addView(card)
            }
        }
    }

    private fun refreshUsbButton() {
        val pair = UsbAdbEngine.findAdbDevice(this)
        if (pair != null) {
            val label = pair.device.productName?.takeIf { it.isNotBlank() } ?: "Android USB Device"
            binding.btnConnectUsb.text = "USB-C Ready: $label (Tap to Connect)"
        } else {
            binding.btnConnectUsb.text = "Connect via USB-C (OTG)"
        }
    }

    private fun connectUsbDevice() {
        connectJob?.cancel()
        binding.btnConnectUsb.isEnabled = false
        binding.btnConnectUsb.text = "Connecting USB-C..."
        binding.btnCancelConnect.visibility = android.view.View.VISIBLE
        binding.btnCancelConnect.setOnClickListener {
            connectJob?.cancel()
            AdbEngine.cancelPendingConnection()
            binding.btnConnectUsb.isEnabled = true
            refreshUsbButton()
            binding.btnCancelConnect.visibility = android.view.View.GONE
            Toast.makeText(this, "USB connection cancelled", Toast.LENGTH_SHORT).show()
        }

        connectJob = lifecycleScope.launch {
            val (success, msg) = AdbEngine.connectUsb()
            binding.btnConnectUsb.isEnabled = true
            refreshUsbButton()
            binding.btnCancelConnect.visibility = android.view.View.GONE

            if (success) {
                val intent = Intent(this@ConnectActivity, MainActivity::class.java)
                intent.putExtra("TARGET", "usb")
                startActivity(intent)
            } else {
                Toast.makeText(this@ConnectActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadSavedDevices() {
        val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("saved_device_list_v2", "") ?: ""
        deviceList.clear()
        if (raw.isNotEmpty()) {
            val items = raw.split(";")
            for (item in items) {
                if (item.contains("|")) {
                    val parts = item.split("|")
                    deviceList.add(DeviceEntry(name = parts[0], address = parts[1], isDiscovered = false))
                } else if (item.isNotBlank()) {
                    val name = if (item.contains(":")) "Android (${item.substringBefore(":")})" else "Android Device"
                    deviceList.add(DeviceEntry(name = name, address = item, isDiscovered = false))
                }
            }
        }
        recentAdapter.updateData(deviceList)
    }

    private fun saveDevice(name: String, address: String) {
        deviceList.removeAll { it.address == address }
        deviceList.add(0, DeviceEntry(name = name, address = address, isDiscovered = false))

        val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
        val raw = deviceList.filter { !it.isDiscovered }.joinToString(";") { "${it.name}|${it.address}" }
        prefs.edit().putString("saved_device_list_v2", raw).apply()
        recentAdapter.updateData(deviceList)
    }

    private fun addDiscoveredDevice(entry: DeviceEntry) {
        val existingIndex = deviceList.indexOfFirst { it.address == entry.address }
        if (existingIndex >= 0) {
            // Update name if generic
            val current = deviceList[existingIndex]
            if (current.name == "Android Device" || current.name.startsWith("Android (")) {
                deviceList[existingIndex] = entry
                recentAdapter.notifyItemChanged(existingIndex)
            }
        } else {
            deviceList.add(0, entry)
            recentAdapter.notifyItemInserted(0)
        }
    }

    private fun removeSavedDevice(entry: DeviceEntry) {
        deviceList.remove(entry)
        val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
        val raw = deviceList.filter { !it.isDiscovered }.joinToString(";") { "${it.name}|${it.address}" }
        prefs.edit().putString("saved_device_list_v2", raw).apply()
        recentAdapter.updateData(deviceList)
        Toast.makeText(this, "Removed ${entry.name}", Toast.LENGTH_SHORT).show()
    }

    private var connectJob: kotlinx.coroutines.Job? = null

    private fun connectDevice(rawIpPort: String, deviceName: String = "Android Device") {
        val ipPort = if (rawIpPort.contains(":")) rawIpPort else "$rawIpPort:5555"
        connectJob?.cancel()
        binding.btnConnect.isEnabled = false
        binding.btnConnect.text = "Connecting..."
        binding.btnCancelConnect.visibility = android.view.View.VISIBLE
        binding.btnCancelConnect.setOnClickListener {
            connectJob?.cancel()
            AdbEngine.cancelPendingConnection()
            binding.btnConnect.isEnabled = true
            binding.btnConnect.text = "Connect"
            binding.btnCancelConnect.visibility = android.view.View.GONE
            Toast.makeText(this, "Connection cancelled", Toast.LENGTH_SHORT).show()
        }

        connectJob = lifecycleScope.launch {
            val (success, message) = AdbEngine.connect(ipPort)

            if (success) {
                binding.btnConnect.isEnabled = true
                binding.btnConnect.text = "Connect"
                binding.btnCancelConnect.visibility = android.view.View.GONE

                saveDevice(deviceName, ipPort)
                getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_ip", ipPort)
                    .apply()

                val intent = Intent(this@ConnectActivity, MainActivity::class.java)
                intent.putExtra("TARGET", ipPort)
                startActivity(intent)
            } else {
                binding.btnConnect.isEnabled = true
                binding.btnConnect.text = "Connect"
                binding.btnCancelConnect.visibility = android.view.View.GONE

                val ipOnly = ipPort.substringBefore(":")
                if (ipPort.endsWith(":5555")) {
                    showRebootReconnectDialog(ipOnly)
                } else {
                    Toast.makeText(this@ConnectActivity, "Connect failed: $message", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showRebootReconnectDialog(ipOnly: String) {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Phone Reconnected or Rebooted")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }

        val tvInfo = TextView(this).apply {
            text = "Connection to $ipOnly:5555 failed.\nIf your phone restarted, enter the active port shown under Wireless Debugging in Developer Options:"
            textSize = 13f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.text_secondary))
            setPadding(0, 0, 0, 16)
        }

        val etPort = TextInputEditText(this).apply {
            hint = "Active Port (e.g. 42923)"
        }
        layout.addView(tvInfo)
        layout.addView(etPort)
        val scroll = ScrollView(this).apply { addView(layout) }
        builder.setView(scroll)

        builder.setPositiveButton("Connect & Re-lock 5555") { _, _ ->
            val port = etPort.text.toString().trim()
            if (port.isNotEmpty()) {
                val fullTarget = if (port.contains(":")) port else "$ipOnly:$port"
                connectDevice(fullTarget)
            }
        }
        builder.setNegativeButton("Cancel", null)
        builder.show()
    }

    private fun showQrDisplayDialog() {
        val session = QrPairingManager.createSession(11)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(32, 24, 32, 24)
        }

        val tvInstructions = TextView(this).apply {
            text = "On the device you want to pair:\n1. Developer options -> Wireless debugging\n2. Tap 'Pair device with QR code'\n3. Scan this QR code:"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, 16)
        }

        val cardView = MaterialCardView(this).apply {
            setCardBackgroundColor(Color.WHITE)
            radius = 16f
            setContentPadding(20, 20, 20, 20)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }

        val dm = resources.displayMetrics
        val qrSizePx = (minOf(dm.widthPixels, dm.heightPixels) * 0.45f).toInt().coerceIn(180, 480)
        val imageView = ImageView(this).apply {
            setImageBitmap(session.bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = FrameLayout.LayoutParams(
                qrSizePx,
                qrSizePx
            ).apply {
                gravity = Gravity.CENTER
            }
        }
        cardView.addView(imageView)

        val tvStatus = TextView(this).apply {
            text = "Listening on Wi-Fi for phone scan...\nPairing Code: ${session.password}"
            textSize = 14f
            setTextColor(com.github.adbhelper.engine.ThemeManager.resolveColorAttr(this@ConnectActivity, com.google.android.material.R.attr.colorPrimary, Color.parseColor("#4CAF50")))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 16, 0, 0)
        }

        layout.addView(tvInstructions)
        layout.addView(cardView)
        layout.addView(tvStatus)

        var dialog: AlertDialog? = null

        val autoPairListener = QrPairingManager.AutoPairListener(this, session) { success, targetOrError ->
            if (success) {
                val ipOnly = targetOrError.substringBefore(":")
                dialog?.dismiss()
                Toast.makeText(this@ConnectActivity, "Paired successfully with $targetOrError!", Toast.LENGTH_LONG).show()

                // If mDNS already discovered the connection port for this IP, connect directly!
                val discovered = deviceList.firstOrNull { it.address.startsWith(ipOnly) }
                if (discovered != null) {
                    connectDevice(discovered.address, discovered.name)
                } else {
                    showPromptConnectionPortDialog(ipOnly)
                }
            } else {
                tvStatus.text = "Pairing attempt failed: $targetOrError"
                tvStatus.setTextColor(Color.RED)
            }
        }
        autoPairListener.start()

        val scroll = ScrollView(this).apply { addView(layout) }
        dialog = AlertDialog.Builder(this)
            .setTitle("Wireless QR Code Pairing")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .setNeutralButton("Pair with PIN instead") { _, _ ->
                dialog?.dismiss()
                showPairDialog()
            }
            .setOnDismissListener {
                autoPairListener.stop()
            }
            .create()

        dialog.show()
    }

    private fun showPromptConnectionPortDialog(ipOnly: String) {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Pairing Complete - Connect Device")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }

        val tvHelp = TextView(this).apply {
            text = "Enter the main port shown on your phone under Wireless debugging (e.g. 42923).\nThe app will connect and automatically lock port 5555 for all future connects!"
            textSize = 13f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.text_secondary))
            setPadding(0, 0, 0, 16)
        }

        val etConnPort = TextInputEditText(this).apply {
            hint = "Connection Port (e.g. 42923 or 5555)"
            setText("5555")
        }
        layout.addView(tvHelp)
        layout.addView(etConnPort)
        val scroll = ScrollView(this).apply { addView(layout) }
        builder.setView(scroll)

        builder.setPositiveButton("Connect") { _, _ ->
            val port = etConnPort.text.toString().trim()
            val target = if (port.contains(":")) port else "$ipOnly:$port"
            connectDevice(target)
        }
        builder.setNegativeButton("Cancel", null)
        builder.show()
    }

    private fun showPairDialog() {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Pair device with pairing code")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }

        val tvHelp = TextView(this).apply {
            text = "On target device, tap 'Pair device with pairing code' and enter the temporary port and code shown:"
            textSize = 13f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@ConnectActivity, R.color.text_secondary))
            setPadding(0, 0, 0, 16)
        }

        val etPairIp = TextInputEditText(this).apply {
            hint = "Pairing IP:Port (e.g. 192.168.1.15:38475)"
            setText(binding.etIpAddress.text.toString())
        }
        val etPairCode = TextInputEditText(this).apply {
            hint = "6-digit Pairing Code (e.g. 123456)"
        }
        layout.addView(tvHelp)
        layout.addView(etPairIp)
        layout.addView(etPairCode)
        val scroll = ScrollView(this).apply { addView(layout) }
        builder.setView(scroll)

        builder.setPositiveButton("Pair") { _, _ ->
            val ipPort = etPairIp.text.toString().trim()
            val code = etPairCode.text.toString().trim()
            if (ipPort.isNotEmpty() && code.isNotEmpty()) {
                executePair(ipPort, code)
            }
        }
        builder.setNegativeButton("Cancel", null)
        builder.show()
    }

    private fun executePair(ipPort: String, code: String) {
        lifecycleScope.launch {
            val (success, message) = AdbEngine.pair(ipPort, code)
            if (success) {
                val ipOnly = ipPort.substringBefore(":")
                Toast.makeText(this@ConnectActivity, "Paired successfully with $ipPort!", Toast.LENGTH_LONG).show()
                showPromptConnectionPortDialog(ipOnly)
            } else {
                Toast.makeText(this@ConnectActivity, "Pairing: $message", Toast.LENGTH_LONG).show()
            }
        }
    }
}
