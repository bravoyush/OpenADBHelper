package com.github.adbhelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.databinding.FragmentTerminalBinding
import com.github.adbhelper.engine.AdbEngine
import kotlinx.coroutines.launch

class TerminalFragment : Fragment() {

    private var _binding: FragmentTerminalBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentTerminalBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnRun.setOnClickListener {
            val cmd = binding.etCommand.text?.toString()?.trim() ?: ""
            if (cmd.isNotEmpty()) {
                binding.tvTerminalOutput.append("\n$ $cmd\n")
                binding.etCommand.setText("")
                lifecycleScope.launch {
                    val out = AdbEngine.shell(cmd)
                    binding.tvTerminalOutput.append(out)
                    binding.tvTerminalOutput.append("\n")
                    binding.scrollTerminal.post {
                        binding.scrollTerminal.fullScroll(View.FOCUS_DOWN)
                    }
                }
            }
        }

        binding.btnClear.setOnClickListener {
            binding.tvTerminalOutput.text = "ADB Shell Ready.\n"
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
