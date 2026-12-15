package com.github.adbhelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.databinding.FragmentOverviewBinding
import com.github.adbhelper.engine.DeviceMonitor
import kotlinx.coroutines.launch

class OverviewFragment : Fragment() {

    private var _binding: FragmentOverviewBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentOverviewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.swipeRefresh.setOnRefreshListener {
            loadMetrics()
        }

        loadMetrics()
    }

    private fun loadMetrics() {
        binding.swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            val metrics = DeviceMonitor.queryMetrics()
            binding.swipeRefresh.isRefreshing = false

            binding.tvDeviceModel.text = metrics.model
            binding.tvAndroidVersion.text = "Android ${metrics.androidVersion} (API / Release)"
            binding.tvResolution.text = "Display: ${metrics.resolution} @ ${metrics.density} dpi"
            binding.tvCpu.text = "CPU Architecture: ${metrics.cpuAbi}"

            // RAM
            binding.tvRam.text = "RAM: ${metrics.ramUsedMb} MB / ${metrics.ramTotalMb} MB"
            if (metrics.ramTotalMb > 0) {
                binding.pbRam.progress = ((metrics.ramUsedMb.toFloat() / metrics.ramTotalMb) * 100).toInt()
            }

            // Storage
            binding.tvStorage.text = String.format("Storage: %.1f GB / %.1f GB", metrics.storageUsedGb, metrics.storageTotalGb)
            if (metrics.storageTotalGb > 0) {
                binding.pbStorage.progress = ((metrics.storageUsedGb / metrics.storageTotalGb) * 100).toInt()
            }

            // Battery
            binding.tvBatteryLevel.text = "Battery Level: ${metrics.batteryPct}%"
            binding.tvBatteryDetails.text = String.format("Temp: %.1f °C | Voltage: %d mV", metrics.batteryTemp, metrics.batteryVolt)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
