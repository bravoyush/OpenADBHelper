package com.github.adbhelper.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.adbhelper.R
import com.github.adbhelper.databinding.ActivityAppDrawerBinding
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.AppLaunchConfig
import com.github.adbhelper.engine.AppLaunchPrefs
import com.github.adbhelper.engine.AppMetaCache
import com.github.adbhelper.engine.LaunchMode
import com.github.adbhelper.engine.PresetManager
import com.github.adbhelper.engine.StreamLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppDrawerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppDrawerBinding
    private val allApps = mutableListOf<AppItem>()
    private val displayedApps = mutableListOf<AppItem>()
    private lateinit var adapter: DrawerAppsAdapter
    private var loadJob: Job? = null
    private var iconJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppDrawerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyResponsiveCardBounds()

        binding.drawerBackdrop.setOnClickListener { finish() }
        binding.drawerCard.setOnClickListener { /* consume */ }

        adapter = DrawerAppsAdapter(
            items = displayedApps,
            onClick = { app ->
                val launched = StreamLauncher.launchApp(
                    context = this,
                    packageName = app.packageName,
                    appLabel = app.label,
                    scope = AppLaunchPrefs.SCOPE_DRAWER
                )
                if (launched) finish()
            },
            onLongClick = { app ->
                showAppProfileDialog(app.packageName, app.label, isDefaultProfile = false)
            }
        )
        binding.rvDrawerApps.layoutManager = GridLayoutManager(this, 4)
        binding.rvDrawerApps.adapter = adapter

        binding.etDrawerSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                filterApps(s?.toString() ?: "")
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        binding.btnDrawerMenu.setOnClickListener { showDrawerMenuPopup() }
        setupQuickConnectPanel()

        handleIntentTarget(intent)
        resolveTargetAndLoad(forceRefresh = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentTarget(intent)
        resolveTargetAndLoad(forceRefresh = false)
    }

    private fun handleIntentTarget(inIntent: Intent?) {
        val targetExtra = inIntent?.getStringExtra("TARGET")
            ?: inIntent?.getStringExtra(StreamLauncher.EXTRA_TARGET)
            ?: inIntent?.data?.getQueryParameter("target")
        if (!targetExtra.isNullOrBlank()) {
            AdbEngine.currentTarget = targetExtra.trim()
        }
    }

    private fun applyResponsiveCardBounds() {
        val dm = resources.displayMetrics
        val density = dm.density
        val maxW = (420 * density).toInt()
        val maxH = (dm.heightPixels * 0.82f).toInt()
        val targetW = (dm.widthPixels - (32 * density).toInt()).coerceAtMost(maxW)
        val lp = binding.drawerCard.layoutParams as android.widget.FrameLayout.LayoutParams
        lp.width = targetW
        lp.height = maxH
        binding.drawerCard.layoutParams = lp
    }

    private fun setupQuickConnectPanel() {
        val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
        val lastTarget = prefs.getString("last_target", null)
            ?: prefs.getString("last_ip", null)
            ?: ""
        if (lastTarget.isNotEmpty() && lastTarget != "usb") {
            binding.etDrawerConnectIp.setText(lastTarget)
        }
        binding.btnDrawerReconnectLast.isEnabled = lastTarget.isNotEmpty()
        binding.btnDrawerReconnectLast.text = if (lastTarget.isNotEmpty()) "Reconnect ($lastTarget)" else "Reconnect Last"

        binding.btnDrawerQuickConnect.setOnClickListener {
            val ipPort = binding.etDrawerConnectIp.text?.toString()?.trim().orEmpty()
            if (ipPort.isEmpty()) {
                Toast.makeText(this, "Enter IP:Port", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            connectFromDrawer(ipPort)
        }
        binding.btnDrawerReconnectLast.setOnClickListener {
            val lt = prefs.getString("last_target", null) ?: prefs.getString("last_ip", null) ?: ""
            if (lt.isNotEmpty()) connectFromDrawer(lt)
        }
        binding.btnDrawerQuickUsb.setOnClickListener {
            connectFromDrawer("usb")
        }
        binding.btnDrawerOpenPair.setOnClickListener {
            startActivity(Intent(this, ConnectActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            finish()
        }

        binding.rvDrawerSavedDevices.layoutManager = LinearLayoutManager(this)
    }

    private fun refreshSavedDevicesList() {
        val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("saved_device_list_v2", "") ?: ""
        val list = mutableListOf<Triple<String, String, String>>()
        if (raw.isNotEmpty()) {
            raw.split(";").forEach { item ->
                if (item.contains("|")) {
                    val parts = item.split("|")
                    val name = parts.getOrNull(0)?.trim().orEmpty().ifEmpty { "Android Device" }
                    val addr = parts.getOrNull(1)?.trim().orEmpty()
                    if (addr.isNotEmpty()) list.add(Triple(addr, name, "saved"))
                } else if (item.isNotBlank()) {
                    list.add(Triple(item.trim(), item.trim(), "saved"))
                }
            }
        }
        binding.tvDrawerSavedHeader.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        binding.rvDrawerSavedDevices.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        binding.rvDrawerSavedDevices.adapter = DrawerDevicesAdapter(
            items = list,
            onSelect = { addr -> connectFromDrawer(addr) },
            onEditProfile = { addr ->
                AdbEngine.currentTarget = addr
                showAppProfileDialog("__DEFAULT_PROFILE__", "Default App Launch Profile", isDefaultProfile = true)
            },
            onMirror = { addr -> connectFromDrawer(addr) }
        )
    }

    private fun connectFromDrawer(target: String) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            binding.tvDrawerDevice.text = "Connecting: $target"
            binding.tvDrawerStatus.text = "Connecting..."
            binding.tvDrawerConnectStatus.text = "Connecting to $target..."
            val (ok, msg) = if (target == "usb") {
                AdbEngine.connectUsb()
            } else {
                val normalized = if (target.contains(":")) target else "$target:5555"
                AdbEngine.connect(normalized)
            }
            if (ok) {
                StreamLauncher.broadcastEvent(
                    this@AppDrawerActivity,
                    StreamLauncher.EVENT_DEVICE_CHANGED,
                    mapOf(StreamLauncher.EXTRA_TARGET to AdbEngine.currentTarget)
                )
                resolveTargetAndLoad(forceRefresh = false)
            } else {
                binding.tvDrawerStatus.text = "Failed"
                binding.tvDrawerConnectStatus.text = "Failed to connect to $target: $msg"
                showConnectPanel(true)
            }
        }
    }

    private fun showConnectPanel(show: Boolean) {
        binding.drawerConnectPanel.visibility = if (show) View.VISIBLE else View.GONE
        binding.rvDrawerApps.visibility = if (show) View.GONE else View.VISIBLE
        if (show) {
            refreshSavedDevicesList()
        }
    }

    private fun resolveTargetAndLoad(forceRefresh: Boolean) {
        loadJob?.cancel()
        iconJob?.cancel()
        loadJob = lifecycleScope.launch {
            binding.tvDrawerStatus.text = "Connecting..."
            if (AdbEngine.currentTarget.isEmpty()) {
                val devices = AdbEngine.getDeviceList()
                val online = devices.firstOrNull()
                if (online != null) {
                    AdbEngine.currentTarget = online
                }
            }
            if (AdbEngine.currentTarget.isEmpty()) {
                val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
                val lastTarget = prefs.getString("last_target", null) ?: prefs.getString("last_ip", null)
                if (!lastTarget.isNullOrBlank()) {
                    binding.tvDrawerDevice.text = "Reconnecting: $lastTarget"
                    binding.tvDrawerStatus.text = "Auto-connecting..."
                    val (ok, _) = if (lastTarget == "usb") {
                        AdbEngine.connectUsb()
                    } else {
                        AdbEngine.connect(lastTarget)
                    }
                    if (!ok) {
                        AdbEngine.currentTarget = ""
                    }
                }
            }
            val target = AdbEngine.currentTarget
            if (target.isEmpty()) {
                binding.tvDrawerDevice.text = "Not connected"
                binding.tvDrawerStatus.text = "Pair / Reconnect"
                binding.tvDrawerConnectStatus.text = "Could not auto-connect. Reconnect below or pick a saved device:"
                allApps.clear()
                filterApps("")
                showConnectPanel(true)
                return@launch
            }
            showConnectPanel(false)

            val name = AdbEngine.getDeviceDisplayName(target)
            binding.tvDrawerDevice.text = if (name != target) "$name ($target)" else target

            if (forceRefresh) {
                AppMetaCache.resetCacheForTarget()
            }

            binding.tvDrawerStatus.text = "Loading apps..."
            val output = AdbEngine.shell("pm list packages -f -3")
            val labels = AppMetaCache.fetchLabels()

            val parsed = withContext(Dispatchers.Default) {
                val list = mutableListOf<AppItem>()
                output.lines().forEach { line ->
                    val clean = line.removePrefix("package:").trim()
                    val eqIdx = clean.lastIndexOf('=')
                    if (eqIdx != -1) {
                        val apk = clean.substring(0, eqIdx)
                        val pkg = clean.substring(eqIdx + 1)
                        if (pkg.isNotEmpty()) {
                            list.add(AppItem(pkg, apk, labels[pkg] ?: pkg))
                        }
                    }
                }
                list.sortBy { it.label.lowercase() }
                list
            }

            allApps.clear()
            allApps.addAll(parsed)
            filterApps(binding.etDrawerSearch.text?.toString() ?: "")
            binding.tvDrawerStatus.text = "${parsed.size} apps"

            StreamLauncher.broadcastEvent(
                this@AppDrawerActivity,
                StreamLauncher.EVENT_APPS_UPDATED,
                mapOf(
                    StreamLauncher.EXTRA_TARGET to target,
                    "count" to parsed.size.toString()
                )
            )

            val ctx = applicationContext
            val pkgsToFetch = parsed.map { it.packageName }
            iconJob = lifecycleScope.launch {
                AppMetaCache.fetchIconsForPackages(ctx, pkgsToFetch) {
                    withContext(Dispatchers.Main) {
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }
    }

    private fun filterApps(query: String) {
        displayedApps.clear()
        if (query.isBlank()) {
            displayedApps.addAll(allApps)
        } else {
            displayedApps.addAll(
                allApps.filter {
                    it.label.contains(query, ignoreCase = true) ||
                        it.packageName.contains(query, ignoreCase = true)
                }
            )
        }
        adapter.notifyDataSetChanged()
    }

    private fun showDrawerMenuPopup() {
        val popupView = layoutInflater.inflate(R.layout.popup_drawer_menu, null)
        val popupW = (binding.drawerCard.width * 0.86f).toInt().coerceAtLeast(280)
        val popup = PopupWindow(
            popupView,
            popupW,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f
            isOutsideTouchable = true
        }

        val rvDevices = popupView.findViewById<RecyclerView>(R.id.rvDrawerDevices)
        val rowRefresh = popupView.findViewById<View>(R.id.rowRefreshApps)
        val rowDefaultProfile = popupView.findViewById<View>(R.id.rowDefaultProfile)
        val rowPinShortcut = popupView.findViewById<View>(R.id.rowPinShortcut)

        rvDevices.layoutManager = LinearLayoutManager(this)
        val deviceRows = mutableListOf<Triple<String, String, String>>() // serial, name, state
        val devAdapter = DrawerDevicesAdapter(
            items = deviceRows,
            onSelect = { serial ->
                popup.dismiss()
                if (AdbEngine.currentTarget != serial) {
                    AdbEngine.currentTarget = serial
                    StreamLauncher.broadcastEvent(
                        this,
                        StreamLauncher.EVENT_DEVICE_CHANGED,
                        mapOf(StreamLauncher.EXTRA_TARGET to serial)
                    )
                    resolveTargetAndLoad(forceRefresh = false)
                }
            },
            onEditProfile = { serial ->
                popup.dismiss()
                AdbEngine.currentTarget = serial
                showAppProfileDialog("__DEFAULT_PROFILE__", "Default App Launch Profile", isDefaultProfile = true)
            },
            onMirror = { serial ->
                popup.dismiss()
                AdbEngine.currentTarget = serial
                startActivity(Intent(this, RemoteActivity::class.java).apply {
                    putExtra("TARGET", serial)
                })
                finish()
            }
        )
        rvDevices.adapter = devAdapter

        lifecycleScope.launch {
            val raw = AdbEngine.getDeviceList()
            val resolved = raw.map { serial ->
                Triple(serial, AdbEngine.getDeviceDisplayName(serial), "device")
            }
            deviceRows.clear()
            deviceRows.addAll(resolved)
            devAdapter.notifyDataSetChanged()
        }

        rowRefresh.setOnClickListener {
            popup.dismiss()
            resolveTargetAndLoad(forceRefresh = true)
        }
        rowDefaultProfile.setOnClickListener {
            popup.dismiss()
            showAppProfileDialog("__DEFAULT_PROFILE__", "Default App Launch Profile", isDefaultProfile = true)
        }
        rowPinShortcut.setOnClickListener {
            popup.dismiss()
            pinDrawerShortcut(this)
        }

        popup.showAsDropDown(binding.btnDrawerMenu, -popupW + binding.btnDrawerMenu.width, 10)
    }

    private fun showAppProfileDialog(pkg: String, title: String, isDefaultProfile: Boolean) {
        val target = AdbEngine.currentTarget
        val saved = if (isDefaultProfile) {
            AppLaunchPrefs.getDefaultProfile(this, target, AppLaunchPrefs.SCOPE_DRAWER)
        } else {
            AppLaunchPrefs.getEffective(this, target, pkg, AppLaunchPrefs.SCOPE_DRAWER)
        }
        val presets = PresetManager.getAllPresets(this)
        val presetNames = presets.map { it.name }

        val dialogView = layoutInflater.inflate(R.layout.dialog_app_info, null)
        val tvLabel = dialogView.findViewById<TextView>(R.id.tvAppInfoLabel)
        val tvPkg = dialogView.findViewById<TextView>(R.id.tvAppInfoPkg)
        val tvDev = dialogView.findViewById<TextView>(R.id.tvAppInfoDevice)
        val rgMode = dialogView.findViewById<RadioGroup>(R.id.rgLaunchMode)
        val spPreset = dialogView.findViewById<Spinner>(R.id.spAppPreset)
        val swFlex = dialogView.findViewById<SwitchCompat>(R.id.swFlexMode)
        val btnLaunch = dialogView.findViewById<android.widget.Button>(R.id.btnAppLaunch)
        val btnResetDefault = dialogView.findViewById<android.widget.Button>(R.id.btnAppClearData)

        // Hide app-management buttons when configuring launch profile in drawer
        listOf(
            R.id.btnAppExtractApk,
            R.id.btnAppDisable,
            R.id.btnAppEnable,
            R.id.btnAppUninstall
        ).forEach { id -> dialogView.findViewById<View>(id)?.visibility = View.GONE }

        tvLabel.text = title
        tvPkg.text = if (isDefaultProfile) "Applies to App Drawer apps without a custom override" else pkg
        tvDev.text = "App Drawer • Device: ${target.ifEmpty { "default" }} (independent from Apps tab)"
        btnLaunch.text = if (isDefaultProfile) "Save Drawer Default" else "Save & Launch"

        if (isDefaultProfile) {
            btnResetDefault?.visibility = View.GONE
        } else {
            btnResetDefault?.visibility = View.VISIBLE
            btnResetDefault?.text = "Reset to Drawer Default"
        }

        when (saved.launchMode) {
            LaunchMode.FREEFORM -> rgMode.check(R.id.rbModeFreeform)
            LaunchMode.SYSTEM_OVERLAY -> rgMode.check(R.id.rbModeSystemOverlay)
            LaunchMode.OVERLAY -> rgMode.check(R.id.rbModeOverlay)
            LaunchMode.FULLSCREEN -> rgMode.check(R.id.rbModeFullscreen)
            LaunchMode.PHONE -> rgMode.check(R.id.rbModePhone)
        }

        spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, presetNames).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spPreset.setSelection(presetNames.indexOf(saved.presetName).coerceAtLeast(0))
        swFlex.isChecked = saved.flexMode

        val dialog = AlertDialog.Builder(this).setView(dialogView).create()
        btnResetDefault?.setOnClickListener {
            AppLaunchPrefs.clear(this, target, pkg, AppLaunchPrefs.SCOPE_DRAWER)
            Toast.makeText(this, "Reset $title to App Drawer default", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        btnLaunch.setOnClickListener {
            val mode = when (rgMode.checkedRadioButtonId) {
                R.id.rbModeSystemOverlay -> LaunchMode.SYSTEM_OVERLAY
                R.id.rbModeOverlay -> LaunchMode.OVERLAY
                R.id.rbModeFullscreen -> LaunchMode.FULLSCREEN
                R.id.rbModePhone -> LaunchMode.PHONE
                else -> LaunchMode.FREEFORM
            }
            val cfg = AppLaunchConfig(
                launchMode = mode,
                presetName = presetNames.getOrElse(spPreset.selectedItemPosition) { "Default" },
                flexMode = swFlex.isChecked
            )
            if (isDefaultProfile) {
                AppLaunchPrefs.saveDefaultProfile(this, target, cfg, AppLaunchPrefs.SCOPE_DRAWER)
                Toast.makeText(this, "Drawer default launch profile saved", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } else {
                AppLaunchPrefs.save(this, target, pkg, cfg, AppLaunchPrefs.SCOPE_DRAWER)
                dialog.dismiss()
                if (StreamLauncher.launchApp(this, pkg, title, configOverride = cfg, scope = AppLaunchPrefs.SCOPE_DRAWER)) {
                    finish()
                }
            }
        }
        dialog.show()
    }

    companion object {
        fun pinDrawerShortcut(context: Context) {
            if (ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                val shortcutIntent = Intent(context, AppDrawerActivity::class.java).apply {
                    action = StreamLauncher.ACTION_OPEN_APP_DRAWER
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val shortcut = ShortcutInfoCompat.Builder(context, "phone_app_drawer")
                    .setShortLabel("App Drawer")
                    .setLongLabel("App Drawer")
                    .setIcon(IconCompat.createWithResource(context, R.drawable.ic_app_drawer_launcher))
                    .setIntent(shortcutIntent)
                    .build()
                ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
                Toast.makeText(context, "Pinning 'App Drawer' shortcut to Home / Taskbar", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Launcher does not support pinned shortcuts", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private class DrawerAppsAdapter(
        private val items: List<AppItem>,
        private val onClick: (AppItem) -> Unit,
        private val onLongClick: (AppItem) -> Unit
    ) : RecyclerView.Adapter<DrawerAppsAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.ivDrawerAppIcon)
            val label: TextView = v.findViewById(R.id.tvDrawerAppLabel)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_drawer_app, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.label.text = item.label
            val bmp = AppMetaCache.getIcon(holder.itemView.context, item.packageName)
            if (bmp != null) {
                holder.icon.setImageBitmap(bmp)
            } else {
                holder.icon.setImageResource(R.mipmap.ic_launcher_round)
            }
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener { onLongClick(item); true }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                holder.itemView.setOnContextClickListener { onLongClick(item); true }
            }
            holder.itemView.setOnGenericMotionListener { _, event ->
                if (event.action == android.view.MotionEvent.ACTION_BUTTON_PRESS &&
                    event.isButtonPressed(android.view.MotionEvent.BUTTON_SECONDARY)
                ) {
                    onLongClick(item)
                    true
                } else {
                    false
                }
            }
        }

        override fun getItemCount(): Int = items.size
    }

    private class DrawerDevicesAdapter(
        private val items: List<Triple<String, String, String>>,
        private val onSelect: (String) -> Unit,
        private val onEditProfile: (String) -> Unit,
        private val onMirror: (String) -> Unit
    ) : RecyclerView.Adapter<DrawerDevicesAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val root: LinearLayout = v.findViewById(R.id.deviceRowRoot)
            val name: TextView = v.findViewById(R.id.tvDeviceName)
            val serial: TextView = v.findViewById(R.id.tvDeviceSerial)
            val active: ImageView = v.findViewById(R.id.ivDeviceActive)
            val btnEdit: ImageButton = v.findViewById(R.id.btnDeviceEdit)
            val btnMirror: ImageButton = v.findViewById(R.id.btnDeviceMirror)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_drawer_device, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val (serial, name, _) = items[position]
            val isActive = serial == AdbEngine.currentTarget
            holder.name.text = name
            holder.serial.text = serial
            holder.active.visibility = if (isActive) View.VISIBLE else View.GONE
            holder.root.setBackgroundResource(
                if (isActive) R.drawable.bg_drawer_device_active else R.drawable.bg_drawer_device_idle
            )
            holder.root.setOnClickListener { onSelect(serial) }
            holder.btnEdit.setOnClickListener { onEditProfile(serial) }
            holder.btnMirror.setOnClickListener { onMirror(serial) }
        }

        override fun getItemCount(): Int = items.size
    }
}
