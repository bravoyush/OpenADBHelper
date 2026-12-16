package com.github.adbhelper.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.github.adbhelper.R
import com.github.adbhelper.databinding.ActivityMainBinding
import com.github.adbhelper.engine.AdbEngine
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val tabTitles by lazy {
        arrayOf(
            getString(R.string.tab_overview),
            getString(R.string.tab_apps),
            getString(R.string.tab_files),
            getString(R.string.tab_processes),
            getString(R.string.tab_display),
            getString(R.string.tab_fastboot),
            getString(R.string.tab_terminal)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.github.adbhelper.engine.ThemeManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnThemeSettings.setOnClickListener {
            com.github.adbhelper.engine.ThemeManager.showThemeDialog(this)
        }

        val target = intent.getStringExtra("TARGET") ?: intent.getStringExtra("device_id") ?: AdbEngine.currentTarget
        if (!target.isNullOrEmpty()) {
            AdbEngine.currentTarget = target
        }
        updateToolbarForCurrentTarget()

        binding.toolbar.setOnClickListener {
            showDeviceDropdownMenu(binding.btnSwitchDevice)
        }
        binding.btnSwitchDevice.setOnClickListener {
            showDeviceDropdownMenu(it)
        }

        binding.btnDisconnect.setOnClickListener {
            lifecycleScope.launch {
                val targetToDrop = AdbEngine.currentTarget
                if (targetToDrop.isNotEmpty()) {
                    AdbEngine.disconnect(targetToDrop)
                } else {
                    AdbEngine.disconnect()
                }
                val remaining = AdbEngine.getDeviceList()
                if (remaining.isNotEmpty()) {
                    switchToTarget(remaining.first())
                } else {
                    finish()
                }
            }
        }

        setupPager()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newTarget = intent.getStringExtra("TARGET") ?: intent.getStringExtra("device_id")
        if (!newTarget.isNullOrEmpty() && newTarget != AdbEngine.currentTarget) {
            switchToTarget(newTarget)
        }
    }

    private fun setupPager() {
        val currentTab = binding.viewPager.currentItem
        binding.viewPager.offscreenPageLimit = 6
        binding.viewPager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = 7

            override fun createFragment(position: Int): Fragment {
                return when (position) {
                    0 -> OverviewFragment()
                    1 -> AppsFragment()
                    2 -> FilesFragment()
                    3 -> ProcessesFragment()
                    4 -> DisplayFragment()
                    5 -> FastbootFragment()
                    6 -> TerminalFragment()
                    else -> OverviewFragment()
                }
            }
        }

        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = tabTitles[position]
        }.attach()
        if (currentTab in 0 until 7) {
            binding.viewPager.setCurrentItem(currentTab, false)
        }
    }

    private fun updateToolbarForCurrentTarget() {
        val targetSnapshot = AdbEngine.currentTarget
        val connLabel = if (targetSnapshot == "usb") "USB-C" else targetSnapshot
        val cached = AdbEngine.getCachedDeviceName(targetSnapshot)
        binding.toolbar.title = if (cached != null) "$cached ($connLabel)" else "Connected ($connLabel)"

        lifecycleScope.launch {
            val phoneName = withContext(Dispatchers.IO) {
                AdbEngine.getDeviceDisplayName(targetSnapshot)
            }
            if (phoneName.isNotEmpty() && AdbEngine.currentTarget == targetSnapshot && !isFinishing && !isDestroyed) {
                binding.toolbar.title = "$phoneName ($connLabel)"
            }
        }
    }

    private fun switchToTarget(newTarget: String) {
        AdbEngine.currentTarget = newTarget
        updateToolbarForCurrentTarget()
        setupPager()
        val label = if (newTarget == "usb") "USB-C" else newTarget
        Toast.makeText(this, "Switched to $label", Toast.LENGTH_SHORT).show()
    }

    private fun showDeviceDropdownMenu(anchor: View) {
        lifecycleScope.launch {
            val devices = AdbEngine.getDeviceList()
            if (isFinishing || isDestroyed) return@launch

            val popup = PopupMenu(this@MainActivity, anchor)
            val menu = popup.menu

            val resolvedNames = withContext(Dispatchers.IO) {
                devices.associateWith { target ->
                    AdbEngine.getCachedDeviceName(target) ?: AdbEngine.getDeviceDisplayName(target)
                }
            }
            if (isFinishing || isDestroyed) return@launch

            devices.forEachIndexed { idx, target ->
                val isCurrent = target == AdbEngine.currentTarget
                val connLabel = if (target == "usb") "USB-C" else target
                val name = resolvedNames[target] ?: connLabel
                val title = if (isCurrent) "✓ $name ($connLabel)" else "$name ($connLabel)"
                menu.add(0, idx, idx, title)
            }

            val streamId = 1000
            val manageId = 1001
            val addId = 1002
            if (devices.isNotEmpty()) {
                menu.add(1, streamId, 100, "▶ Stream Current Device")
                menu.add(1, manageId, 101, "Manage / Drop Devices...")
            }
            menu.add(2, addId, 102, "+ Connect Another Device")

            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    in devices.indices -> {
                        val chosen = devices[item.itemId]
                        if (chosen != AdbEngine.currentTarget) {
                            switchToTarget(chosen)
                        }
                        true
                    }
                    streamId -> {
                        val i = Intent(this@MainActivity, RemoteActivity::class.java)
                        i.putExtra("TARGET", AdbEngine.currentTarget)
                        startActivity(i)
                        true
                    }
                    manageId -> {
                        showDeviceSwitcherDialog()
                        true
                    }
                    addId -> {
                        startActivity(Intent(this@MainActivity, ConnectActivity::class.java))
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
    }

    private fun showDeviceSwitcherDialog() {
        lifecycleScope.launch {
            val devices = AdbEngine.getDeviceList()
            if (isFinishing || isDestroyed) return@launch

            val dp = resources.displayMetrics.density
            fun dpPx(v: Int) = (v * dp).toInt()

            val container = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpPx(16), dpPx(12), dpPx(16), dpPx(12))
            }

            var dialog: AlertDialog? = null

            if (devices.isEmpty()) {
                container.addView(TextView(this@MainActivity).apply {
                    text = "No active ADB connections."
                    setTextColor(Color.LTGRAY)
                    textSize = 14f
                })
            } else {
                for (target in devices) {
                    val isCurrent = target == AdbEngine.currentTarget
                    val connLabel = if (target == "usb") "USB-C" else target
                    val cached = AdbEngine.getCachedDeviceName(target)

                    val card = com.google.android.material.card.MaterialCardView(this@MainActivity).apply {
                        setCardBackgroundColor(Color.parseColor("#1E2630"))
                        radius = 10 * dp
                        strokeWidth = (1 * dp).toInt()
                        strokeColor = if (isCurrent) Color.parseColor("#4CAF50") else Color.parseColor("#2E3846")
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dpPx(8) }
                    }

                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dpPx(12), dpPx(10), dpPx(12), dpPx(10))
                    }

                    val tvTitle = TextView(this@MainActivity).apply {
                        text = (if (cached != null) "$cached ($connLabel)" else connLabel) + if (isCurrent) "  [ACTIVE]" else ""
                        textSize = 14f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(if (isCurrent) Color.parseColor("#4CAF50") else Color.WHITE)
                    }
                    row.addView(tvTitle)

                    if (cached == null) {
                        lifecycleScope.launch {
                            val name = AdbEngine.getDeviceDisplayName(target)
                            if (!isFinishing && !isDestroyed) {
                                tvTitle.text = "$name ($connLabel)" + if (isCurrent) "  [ACTIVE]" else ""
                            }
                        }
                    }

                    val btnRow = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dpPx(8), 0, 0)
                    }

                    val btnUse = com.google.android.material.button.MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle
                    ).apply {
                        text = if (isCurrent) "Active" else "Switch"
                        isEnabled = !isCurrent
                        textSize = 12f
                        isAllCaps = false
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dpPx(6)
                        }
                        setOnClickListener {
                            dialog?.dismiss()
                            switchToTarget(target)
                        }
                    }

                    val btnStream = com.google.android.material.button.MaterialButton(this@MainActivity).apply {
                        text = "Stream"
                        textSize = 12f
                        isAllCaps = false
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dpPx(6)
                        }
                        setOnClickListener {
                            dialog?.dismiss()
                            AdbEngine.currentTarget = target
                            val i = Intent(this@MainActivity, RemoteActivity::class.java)
                            i.putExtra("TARGET", target)
                            startActivity(i)
                        }
                    }

                    val btnDrop = com.google.android.material.button.MaterialButton(
                        this@MainActivity,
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
                                dialog?.dismiss()
                                val remaining = AdbEngine.getDeviceList()
                                if (remaining.isEmpty()) {
                                    finish()
                                } else {
                                    if (target == AdbEngine.currentTarget || AdbEngine.currentTarget.isEmpty()) {
                                        switchToTarget(remaining.first())
                                    }
                                    showDeviceSwitcherDialog()
                                }
                            }
                        }
                    }

                    btnRow.addView(btnUse)
                    btnRow.addView(btnStream)
                    btnRow.addView(btnDrop)
                    row.addView(btnRow)
                    card.addView(row)
                    container.addView(card)
                }
            }

            val scroll = ScrollView(this@MainActivity).apply { addView(container) }
            dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("Connected Devices (${devices.size})")
                .setView(scroll)
                .setNeutralButton("+ Connect Another") { _, _ ->
                    startActivity(Intent(this@MainActivity, ConnectActivity::class.java))
                }
                .setPositiveButton("Close", null)
                .create()
            dialog.show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
