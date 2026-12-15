package com.github.adbhelper.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.github.adbhelper.R
import com.github.adbhelper.databinding.FragmentDisplayBinding
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.PresetManager
import com.github.adbhelper.engine.ScrcpyPreset
import java.util.UUID

class DisplayFragment : Fragment() {

    private var _binding: FragmentDisplayBinding? = null
    private val binding get() = _binding!!
    private var currentPreset: ScrcpyPreset? = null
    private var isAdvancedVisible = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDisplayBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Load selected preset (defaults to "Default" permanent preset)
        val allPresets = PresetManager.getAllPresets(requireContext())
        val selectedId = PresetManager.getSelectedPresetId(requireContext())
        val initial = allPresets.firstOrNull { it.id == selectedId } ?: allPresets.first()
        applyPresetToUi(initial)

        // Preset picker dialog
        binding.rowPreset.setOnClickListener {
            val presets = PresetManager.getAllPresets(requireContext())
            val names = presets.map { it.name }.toTypedArray()
            AlertDialog.Builder(requireContext())
                .setTitle("Select Display Preset")
                .setItems(names) { _, which ->
                    val picked = presets[which]
                    PresetManager.setSelectedPresetId(requireContext(), picked.id)
                    applyPresetToUi(picked)
                }
                .show()
        }

        // Edit custom preset name
        binding.btnEditPreset.setOnClickListener {
            val preset = currentPreset ?: return@setOnClickListener
            if (preset.isPermanent) return@setOnClickListener
            showRenamePresetDialog(preset)
        }

        // Delete custom preset
        binding.btnDeletePreset.setOnClickListener {
            val preset = currentPreset ?: return@setOnClickListener
            if (preset.isPermanent) return@setOnClickListener
            AlertDialog.Builder(requireContext())
                .setTitle("Delete Preset")
                .setMessage("Delete preset '${preset.name}'?")
                .setPositiveButton("Delete") { _, _ ->
                    PresetManager.deletePreset(requireContext(), preset.id)
                    val fallback = PresetManager.getAllPresets(requireContext()).first()
                    applyPresetToUi(fallback)
                    Toast.makeText(requireContext(), "Preset deleted", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Collapsible advanced section toggle
        binding.rowAdvancedToggle.setOnClickListener {
            isAdvancedVisible = !isAdvancedVisible
            binding.layoutAdvancedSettings.visibility = if (isAdvancedVisible) View.VISIBLE else View.GONE
            binding.tvAdvancedToggleHint.text = if (isAdvancedVisible) "Hide" else "Show"
        }

        // Target Phone Resolution (wm size)
        binding.rowTargetWmSize.setOnClickListener {
            val (tabSize, _) = PresetManager.getTabletMetrics(requireContext())
            val options = arrayOf("Original", "Match Tablet ($tabSize)", "Custom...")
            AlertDialog.Builder(requireContext())
                .setTitle("Phone Resolution (wm size)")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> binding.tvTargetWmSizeVal.text = "Original"
                        1 -> binding.tvTargetWmSizeVal.text = "Match Tablet"
                        2 -> showCustomTextDialog("Custom Resolution", "e.g. 1024x768 or 1280x800", binding.tvTargetWmSizeVal.text.toString()) {
                            binding.tvTargetWmSizeVal.text = it
                        }
                    }
                }
                .show()
        }

        // Target Phone DPI (wm density)
        binding.rowTargetWmDpi.setOnClickListener {
            val (_, tabDpi) = PresetManager.getTabletMetrics(requireContext())
            val options = arrayOf("Original", "Match Tablet (${tabDpi}dpi)", "Custom...")
            AlertDialog.Builder(requireContext())
                .setTitle("Phone DPI (wm density)")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> binding.tvTargetWmDpiVal.text = "Original"
                        1 -> binding.tvTargetWmDpiVal.text = "Match Tablet"
                        2 -> showCustomTextDialog("Custom DPI", "e.g. 160 or 213", binding.tvTargetWmDpiVal.text.toString()) {
                            binding.tvTargetWmDpiVal.text = it
                        }
                    }
                }
                .show()
        }

        // Stream Resolution picker
        binding.rowResolution.setOnClickListener {
            val options = arrayOf(getString(R.string.auto_adjust), "720p", "1080p", "Original")
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.resolution)
                .setItems(options) { _, which ->
                    binding.tvResolutionVal.text = options[which]
                }
                .show()
        }

        // Bitrate picker
        binding.rowBitrate.setOnClickListener {
            val options = arrayOf("4Mbps", "8Mbps", "12Mbps", "16Mbps")
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.bitrate)
                .setItems(options) { _, which ->
                    binding.tvBitrateVal.text = options[which]
                }
                .show()
        }

        // Aspect ratio picker
        binding.rowAspectRatio.setOnClickListener {
            val options = arrayOf(getString(R.string.keep_original), "Stretch Fullscreen")
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.aspect_ratio)
                .setItems(options) { _, which ->
                    binding.tvAspectRatioVal.text = options[which]
                }
                .show()
        }

        // Navbar position picker
        binding.rowNavbar.setOnClickListener {
            val options = arrayOf(getString(R.string.floating), getString(R.string.bottom), getString(R.string.do_not_show))
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.navbar_position)
                .setItems(options) { _, which ->
                    binding.tvNavbarVal.text = options[which]
                }
                .show()
        }

        // Load saved orientation & audio preferences
        val prefs = requireContext().getSharedPreferences("adb_helper_prefs", android.content.Context.MODE_PRIVATE)
        binding.tvOrientationVal.text = prefs.getString("remote_orientation", "Auto Rotate") ?: "Auto Rotate"
        binding.cbAudio.isChecked = prefs.getBoolean("remote_audio", false)
        binding.cbAudio.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("remote_audio", isChecked).apply()
        }
        binding.cbIgnoreNotch.isChecked = prefs.getBoolean("remote_ignore_notch", false)
        binding.cbIgnoreNotch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("remote_ignore_notch", isChecked).apply()
        }
        binding.cbUsbRaw.isChecked = prefs.getBoolean("remote_usb_raw", false)
        binding.cbUsbRaw.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("remote_usb_raw", isChecked).apply()
        }
        binding.cbShowStats.isChecked = prefs.getBoolean("remote_show_stats", false)
        binding.cbShowStats.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("remote_show_stats", isChecked).apply()
        }

        binding.rowOrientation.setOnClickListener {
            val options = arrayOf("Auto Rotate", "Follow Host (No Force)", "Lock Landscape", "Lock Portrait")
            AlertDialog.Builder(requireContext())
                .setTitle("Stream Orientation")
                .setItems(options) { _, which ->
                    val chosen = options[which]
                    binding.tvOrientationVal.text = chosen
                    prefs.edit().putString("remote_orientation", chosen).apply()
                }
                .show()
        }

        binding.tvPerfModeVal.text = prefs.getString("remote_perf_mode", "Standard") ?: "Standard"
        binding.rowPerfMode.setOnClickListener {
            val options = arrayOf(
                "Standard",
                "Low-Latency (No Quality Loss)",
                "Ultra-Fast Gaming (Lower Quality)"
            )
            AlertDialog.Builder(requireContext())
                .setTitle("Performance Mode")
                .setItems(options) { _, which ->
                    val chosen = options[which]
                    binding.tvPerfModeVal.text = chosen
                    prefs.edit().putString("remote_perf_mode", chosen).apply()
                }
                .show()
        }

        binding.tvMaxFpsVal.text = prefs.getString("remote_max_fps", "Auto") ?: "Auto"
        binding.rowMaxFps.setOnClickListener {
            val options = arrayOf("Auto", "60", "90", "120")
            AlertDialog.Builder(requireContext())
                .setTitle("Max FPS")
                .setItems(options) { _, which ->
                    val chosen = options[which]
                    binding.tvMaxFpsVal.text = if (chosen == "Auto") "Auto" else "$chosen fps"
                    prefs.edit().putString("remote_max_fps", chosen).apply()
                }
                .show()
        }

        // Save as Custom Preset
        binding.btnSavePreset.setOnClickListener {
            val active = currentPreset
            if (active != null && !active.isPermanent) {
                AlertDialog.Builder(requireContext())
                    .setTitle("Save Preset")
                    .setItems(arrayOf("Update '${active.name}'", "Save as New Preset...")) { _, which ->
                        if (which == 0) {
                            val updated = collectUiAsPreset(active.id, active.name, isPermanent = false)
                            PresetManager.addOrUpdatePreset(requireContext(), updated)
                            applyPresetToUi(updated)
                            Toast.makeText(requireContext(), "Updated '${updated.name}'", Toast.LENGTH_SHORT).show()
                        } else {
                            promptNewPresetName()
                        }
                    }
                    .show()
            } else {
                promptNewPresetName()
            }
        }

        // Launch Remote Control Button
        binding.btnConnectRemote.setOnClickListener {
            val (tabSize, tabDpi) = PresetManager.getTabletMetrics(requireContext())
            val rawWmSize = binding.tvTargetWmSizeVal.text.toString()
            val rawWmDpi = binding.tvTargetWmDpiVal.text.toString()

            val resolvedWmSize = if (rawWmSize == "Match Tablet") tabSize else rawWmSize
            val resolvedWmDpi = if (rawWmDpi == "Match Tablet") tabDpi else rawWmDpi

            val intent = Intent(requireContext(), RemoteActivity::class.java).apply {
                putExtra("EXTRA_RESOLUTION", binding.tvResolutionVal.text.toString())
                putExtra("EXTRA_TARGET_WM_SIZE", resolvedWmSize)
                putExtra("EXTRA_TARGET_WM_DPI", resolvedWmDpi)
                putExtra("EXTRA_BITRATE", binding.tvBitrateVal.text.toString())
                putExtra("EXTRA_ASPECT", binding.tvAspectRatioVal.text.toString())
                putExtra("EXTRA_NAVBAR", binding.tvNavbarVal.text.toString())
                putExtra("EXTRA_FULLSCREEN", binding.cbFullscreen.isChecked)
                putExtra("EXTRA_SCREEN_OFF", binding.cbScreenOff.isChecked)
                putExtra("EXTRA_COMPAT_MODE", binding.cbCompatMode.isChecked)
                putExtra("EXTRA_ORIENTATION", binding.tvOrientationVal.text.toString())
                putExtra("TARGET", AdbEngine.currentTarget)
            }
            startActivity(intent)
        }
    }

    private fun applyPresetToUi(preset: ScrcpyPreset) {
        currentPreset = preset
        binding.tvPresetVal.text = preset.name
        binding.tvTargetWmSizeVal.text = preset.targetWmSize
        binding.tvTargetWmDpiVal.text = preset.targetWmDpi
        binding.tvResolutionVal.text = preset.streamResolution
        binding.tvBitrateVal.text = preset.bitrate
        binding.tvAspectRatioVal.text = preset.aspectRatio
        binding.tvNavbarVal.text = preset.navbarPos
        binding.cbFullscreen.isChecked = preset.fullscreen
        binding.cbScreenOff.isChecked = preset.screenOff
        binding.cbCompatMode.isChecked = preset.compatMode

        val customVisibility = if (preset.isPermanent) View.GONE else View.VISIBLE
        binding.btnEditPreset.visibility = customVisibility
        binding.btnDeletePreset.visibility = customVisibility
    }

    private fun collectUiAsPreset(id: String, name: String, isPermanent: Boolean): ScrcpyPreset {
        return ScrcpyPreset(
            id = id,
            name = name,
            isPermanent = isPermanent,
            streamResolution = binding.tvResolutionVal.text.toString(),
            targetWmSize = binding.tvTargetWmSizeVal.text.toString(),
            targetWmDpi = binding.tvTargetWmDpiVal.text.toString(),
            bitrate = binding.tvBitrateVal.text.toString(),
            aspectRatio = binding.tvAspectRatioVal.text.toString(),
            navbarPos = binding.tvNavbarVal.text.toString(),
            fullscreen = binding.cbFullscreen.isChecked,
            screenOff = binding.cbScreenOff.isChecked,
            compatMode = binding.cbCompatMode.isChecked
        )
    }

    private fun promptNewPresetName() {
        showCustomTextDialog("New Preset Name", "e.g. Gaming 1080p or Tablet 160dpi", "") { name ->
            val created = collectUiAsPreset(UUID.randomUUID().toString(), name, isPermanent = false)
            PresetManager.addOrUpdatePreset(requireContext(), created)
            applyPresetToUi(created)
            Toast.makeText(requireContext(), "Saved preset '$name'", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showRenamePresetDialog(preset: ScrcpyPreset) {
        showCustomTextDialog("Rename Preset", "Preset name", preset.name) { newName ->
            val updated = preset.copy(name = newName)
            PresetManager.addOrUpdatePreset(requireContext(), updated)
            applyPresetToUi(updated)
        }
    }

    private fun showCustomTextDialog(title: String, hint: String, initial: String, onSave: (String) -> Unit) {
        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val et = EditText(requireContext()).apply {
            this.hint = hint
            if (initial.isNotEmpty() && initial != "Original" && initial != "Match Tablet") {
                setText(initial)
            }
        }
        container.addView(et)

        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val value = et.text.toString().trim()
                if (value.isNotEmpty()) onSave(value)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
