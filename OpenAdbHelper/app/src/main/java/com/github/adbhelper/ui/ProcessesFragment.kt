package com.github.adbhelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.adbhelper.databinding.FragmentProcessBinding
import com.github.adbhelper.databinding.ItemProcessBinding
import com.github.adbhelper.engine.AdbEngine
import kotlinx.coroutines.launch

data class ProcessEntry(val pid: String, val user: String, val name: String)

class ProcessesFragment : Fragment() {

    private var _binding: FragmentProcessBinding? = null
    private val binding get() = _binding!!
    private val procList = mutableListOf<ProcessEntry>()
    private lateinit var adapter: ProcessAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentProcessBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = ProcessAdapter(procList) { entry ->
            lifecycleScope.launch {
                AdbEngine.shell("kill -9 ${entry.pid}")
                loadProcesses()
            }
        }
        binding.rvProcesses.layoutManager = LinearLayoutManager(requireContext())
        binding.rvProcesses.adapter = adapter

        loadProcesses()
    }

    private fun loadProcesses() {
        lifecycleScope.launch {
            val out = AdbEngine.shell("ps -A")
            val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val list = mutableListOf<ProcessEntry>()
                out.lines().forEachIndexed { index, line ->
                    if (index > 0) {
                        val tokens = line.trim().split("\\s+".toRegex())
                        if (tokens.size >= 9) {
                            list.add(ProcessEntry(tokens[1], tokens[0], tokens[8]))
                        }
                    }
                }
                list
            }
            procList.clear()
            procList.addAll(parsed)
            adapter.notifyDataSetChanged()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    inner class ProcessAdapter(
        private val items: List<ProcessEntry>,
        private val onKill: (ProcessEntry) -> Unit
    ) : RecyclerView.Adapter<ProcessAdapter.ViewHolder>() {

        inner class ViewHolder(val b: ItemProcessBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemProcessBinding.inflate(layoutInflater, parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.b.tvProcessName.text = item.name
            holder.b.tvProcessDetails.text = "PID: ${item.pid} | User: ${item.user}"
            holder.b.btnKillProcess.setOnClickListener { onKill(item) }
        }
    }
}
