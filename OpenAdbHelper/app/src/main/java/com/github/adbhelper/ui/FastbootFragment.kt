package com.github.adbhelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.databinding.FragmentFastbootBinding
import com.github.adbhelper.engine.AdbEngine
import kotlinx.coroutines.launch

class FastbootFragment : Fragment() {

    private var _binding: FragmentFastbootBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentFastbootBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnDetectFastboot.setOnClickListener {
            lifecycleScope.launch {
                val out = AdbEngine.executeRaw("${AdbEngine.fastbootFile.absolutePath} devices")
                if (out.isNotEmpty()) {
                    binding.tvFastbootStatus.text = "Device Detected:\n$out"
                    binding.tvFastbootStatus.setTextColor(resources.getColor(com.github.adbhelper.R.color.status_green))
                } else {
                    binding.tvFastbootStatus.text = "Status: No Fastboot device detected.\n(Ensure device is in bootloader mode & connected via OTG)"
                    binding.tvFastbootStatus.setTextColor(resources.getColor(com.github.adbhelper.R.color.status_red))
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
