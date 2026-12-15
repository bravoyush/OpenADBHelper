package com.github.adbhelper.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.adbhelper.R
import com.github.adbhelper.databinding.FragmentAppsBinding
import com.github.adbhelper.databinding.ItemAppBinding
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.AppMetaCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AppItem(
    val packageName: String,
    val apkPath: String,
    var label: String = packageName
)

class AppsFragment : Fragment() {

    private var _binding: FragmentAppsBinding? = null
    private val binding get() = _binding!!
    private val allApps = mutableListOf<AppItem>()
    private val displayedApps = mutableListOf<AppItem>()
    private lateinit var adapter: AppsAdapter
    private var iconJob: Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentAppsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = AppsAdapter(displayedApps) { app ->
            showAppOptions(app)
        }
        binding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvApps.adapter = adapter

        binding.chipGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.chipUser -> loadApps("-3")
                R.id.chipSystem -> loadApps("-s")
                R.id.chipDisabled -> loadApps("-d")
                else -> loadApps("")
            }
        }

        binding.etSearchApp.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                filterApps(s?.toString() ?: "")
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        binding.btnOpenDrawer.setOnClickListener {
            startActivity(android.content.Intent(requireContext(), AppDrawerActivity::class.java))
        }
        binding.btnPinDrawer.setOnClickListener {
            AppDrawerActivity.pinDrawerShortcut(requireContext())
        }

        loadApps("-3")
    }

    private fun loadApps(filterFlag: String) {
        iconJob?.cancel()
        lifecycleScope.launch {
            val output = AdbEngine.shell("pm list packages -f $filterFlag")
            // Fetch human-readable labels via lightweight app_helper.jar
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
                            val label = labels[pkg] ?: pkg
                            list.add(AppItem(pkg, apk, label))
                        }
                    }
                }
                list.sortBy { it.label.lowercase() }
                list
            }

            if (_binding == null) return@launch
            allApps.clear()
            allApps.addAll(parsed)
            filterApps(binding.etSearchApp.text?.toString() ?: "")

            // Progressively fetch & cache missing app icons in the background
            val ctx = context?.applicationContext ?: return@launch
            val pkgsToFetch = parsed.map { it.packageName }
            iconJob = lifecycleScope.launch {
                AppMetaCache.fetchIconsForPackages(ctx, pkgsToFetch) {
                    withContext(Dispatchers.Main) {
                        if (_binding != null) {
                            adapter.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
    }

    private fun filterApps(query: String) {
        displayedApps.clear()
        if (query.isEmpty()) {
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

    private fun showAppOptions(app: AppItem) {
        val ctx = requireContext()
        val deviceTarget = AdbEngine.currentTarget
        val saved = com.github.adbhelper.engine.AppLaunchPrefs.get(ctx, deviceTarget, app.packageName)
        val presets = com.github.adbhelper.engine.PresetManager.getAllPresets(ctx)

        val dialogView = layoutInflater.inflate(com.github.adbhelper.R.layout.dialog_app_info, null)
        val ivIcon = dialogView.findViewById<android.widget.ImageView>(com.github.adbhelper.R.id.ivAppInfoIcon)
        val tvLabel = dialogView.findViewById<android.widget.TextView>(com.github.adbhelper.R.id.tvAppInfoLabel)
        val tvPkg = dialogView.findViewById<android.widget.TextView>(com.github.adbhelper.R.id.tvAppInfoPkg)
        val tvDev = dialogView.findViewById<android.widget.TextView>(com.github.adbhelper.R.id.tvAppInfoDevice)
        val rgMode = dialogView.findViewById<android.widget.RadioGroup>(com.github.adbhelper.R.id.rgLaunchMode)
        val spPreset = dialogView.findViewById<android.widget.Spinner>(com.github.adbhelper.R.id.spAppPreset)
        val swFlex = dialogView.findViewById<androidx.appcompat.widget.SwitchCompat>(com.github.adbhelper.R.id.swFlexMode)
        val btnLaunch = dialogView.findViewById<android.widget.Button>(com.github.adbhelper.R.id.btnAppLaunch)
        val btnExtract = dialogView.findViewById<android.widget.Button>(com.github.adbhelper.R.id.btnAppExtractApk)
        val btnClear = dialogView.findViewById<android.widget.Button>(com.github.adbhelper.R.id.btnAppClearData)
        val btnDisable = dialogView.findViewById<android.widget.Button>(com.github.adbhelper.R.id.btnAppDisable)
        val btnEnable = dialogView.findViewById<android.widget.Button>(com.github.adbhelper.R.id.btnAppEnable)
        val btnUninstall = dialogView.findViewById<android.widget.Button>(com.github.adbhelper.R.id.btnAppUninstall)

        val bmp = AppMetaCache.getIcon(ctx, app.packageName)
        if (bmp != null) ivIcon.setImageBitmap(bmp)
        tvLabel.text = app.label
        tvPkg.text = app.packageName
        tvDev.text = "Saved for device: ${deviceTarget.ifEmpty { "default" }}"

        when (saved.launchMode) {
            com.github.adbhelper.engine.LaunchMode.FREEFORM -> rgMode.check(com.github.adbhelper.R.id.rbModeFreeform)
            com.github.adbhelper.engine.LaunchMode.SYSTEM_OVERLAY -> rgMode.check(com.github.adbhelper.R.id.rbModeSystemOverlay)
            com.github.adbhelper.engine.LaunchMode.OVERLAY -> rgMode.check(com.github.adbhelper.R.id.rbModeOverlay)
            com.github.adbhelper.engine.LaunchMode.FULLSCREEN -> rgMode.check(com.github.adbhelper.R.id.rbModeFullscreen)
            com.github.adbhelper.engine.LaunchMode.PHONE -> rgMode.check(com.github.adbhelper.R.id.rbModePhone)
        }

        val presetNames = presets.map { it.name }
        val spinnerAdapter = android.widget.ArrayAdapter(ctx, android.R.layout.simple_spinner_item, presetNames).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spPreset.adapter = spinnerAdapter
        val savedPresetIdx = presetNames.indexOf(saved.presetName).coerceAtLeast(0)
        spPreset.setSelection(savedPresetIdx)

        swFlex.isChecked = saved.flexMode

        fun selectedMode(): com.github.adbhelper.engine.LaunchMode = when (rgMode.checkedRadioButtonId) {
            com.github.adbhelper.R.id.rbModeSystemOverlay -> com.github.adbhelper.engine.LaunchMode.SYSTEM_OVERLAY
            com.github.adbhelper.R.id.rbModeOverlay -> com.github.adbhelper.engine.LaunchMode.OVERLAY
            com.github.adbhelper.R.id.rbModeFullscreen -> com.github.adbhelper.engine.LaunchMode.FULLSCREEN
            com.github.adbhelper.R.id.rbModePhone -> com.github.adbhelper.engine.LaunchMode.PHONE
            else -> com.github.adbhelper.engine.LaunchMode.FREEFORM
        }

        fun updateControlsAvailability() {
            val m = selectedMode()
            val supportsStream = m != com.github.adbhelper.engine.LaunchMode.PHONE
            val supportsFreeResize = m == com.github.adbhelper.engine.LaunchMode.FREEFORM ||
                m == com.github.adbhelper.engine.LaunchMode.SYSTEM_OVERLAY ||
                m == com.github.adbhelper.engine.LaunchMode.OVERLAY
            spPreset.isEnabled = supportsStream
            swFlex.isEnabled = supportsFreeResize
            swFlex.alpha = if (supportsFreeResize) 1.0f else 0.45f
        }
        updateControlsAvailability()

        fun buildCurrentConfig(): com.github.adbhelper.engine.AppLaunchConfig {
            val presetName = presetNames.getOrElse(spPreset.selectedItemPosition) { "Default" }
            return com.github.adbhelper.engine.AppLaunchConfig(
                launchMode = selectedMode(),
                presetName = presetName,
                flexMode = swFlex.isChecked
            )
        }

        rgMode.setOnCheckedChangeListener { _, _ ->
            updateControlsAvailability()
            com.github.adbhelper.engine.AppLaunchPrefs.save(ctx, deviceTarget, app.packageName, buildCurrentConfig())
        }
        swFlex.setOnCheckedChangeListener { _, _ ->
            com.github.adbhelper.engine.AppLaunchPrefs.save(ctx, deviceTarget, app.packageName, buildCurrentConfig())
        }
        spPreset.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                com.github.adbhelper.engine.AppLaunchPrefs.save(ctx, deviceTarget, app.packageName, buildCurrentConfig())
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val dialog = AlertDialog.Builder(ctx)
            .setView(dialogView)
            .create()

        btnLaunch.setOnClickListener {
            val cfg = buildCurrentConfig()
            com.github.adbhelper.engine.AppLaunchPrefs.save(ctx, deviceTarget, app.packageName, cfg)
            dialog.dismiss()
            launchAppWithConfig(app, cfg, presets)
        }

        btnExtract.setOnClickListener {
            dialog.dismiss()
            lifecycleScope.launch {
                val local = "/sdcard/Download/${app.packageName}.apk"
                AdbEngine.pull(app.apkPath, local)
                Toast.makeText(ctx, "Saved to $local", Toast.LENGTH_SHORT).show()
            }
        }
        btnClear.setOnClickListener {
            dialog.dismiss()
            lifecycleScope.launch {
                AdbEngine.shell("pm clear ${app.packageName}")
                Toast.makeText(ctx, "Cleared data for ${app.label}", Toast.LENGTH_SHORT).show()
            }
        }
        btnDisable.setOnClickListener {
            dialog.dismiss()
            lifecycleScope.launch {
                AdbEngine.shell("pm disable-user ${app.packageName}")
                Toast.makeText(ctx, "Disabled ${app.label}", Toast.LENGTH_SHORT).show()
            }
        }
        btnEnable.setOnClickListener {
            dialog.dismiss()
            lifecycleScope.launch {
                AdbEngine.shell("pm enable ${app.packageName}")
                Toast.makeText(ctx, "Enabled ${app.label}", Toast.LENGTH_SHORT).show()
            }
        }
        btnUninstall.setOnClickListener {
            dialog.dismiss()
            lifecycleScope.launch {
                AdbEngine.shell("pm uninstall -k ${app.packageName}")
                Toast.makeText(ctx, "Uninstalled ${app.label}", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
    }

    private fun launchAppWithConfig(
        app: AppItem,
        cfg: com.github.adbhelper.engine.AppLaunchConfig,
        presets: List<com.github.adbhelper.engine.ScrcpyPreset>
    ) {
        com.github.adbhelper.engine.StreamLauncher.launchApp(
            context = requireContext(),
            packageName = app.packageName,
            appLabel = app.label,
            configOverride = cfg
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        iconJob?.cancel()
        _binding = null
    }

    inner class AppsAdapter(
        private val items: List<AppItem>,
        private val onItemClick: (AppItem) -> Unit
    ) : RecyclerView.Adapter<AppsAdapter.ViewHolder>() {

        inner class ViewHolder(val b: ItemAppBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemAppBinding.inflate(layoutInflater, parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.b.tvPackageName.text = item.label
            holder.b.tvApkPath.text = item.packageName
            val bmp = AppMetaCache.getIcon(holder.itemView.context, item.packageName)
            if (bmp != null) {
                holder.b.ivAppIcon.setImageBitmap(bmp)
            } else {
                holder.b.ivAppIcon.setImageResource(R.mipmap.ic_launcher)
            }
            holder.b.btnAppOptions.setOnClickListener { onItemClick(item) }
            holder.itemView.setOnClickListener { onItemClick(item) }
        }
    }
}
