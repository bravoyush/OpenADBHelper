package com.github.adbhelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.adbhelper.databinding.FragmentFilesBinding
import com.github.adbhelper.databinding.ItemFileBinding
import com.github.adbhelper.engine.AdbEngine
import kotlinx.coroutines.launch

data class FileEntry(
    val name: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val permissions: String,
    val size: String
)

class FilesFragment : Fragment() {

    private var _binding: FragmentFilesBinding? = null
    private val binding get() = _binding!!
    private var currentPath = "/sdcard"
    private val fileList = mutableListOf<FileEntry>()
    private lateinit var adapter: FilesAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentFilesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = FilesAdapter(fileList) { entry ->
            if (entry.isDirectory || entry.isSymlink) {
                currentPath = if (currentPath == "/") "/${entry.name}" else "$currentPath/${entry.name}"
                loadDirectory(currentPath)
            } else {
                showFileOptions(entry)
            }
        }
        binding.rvFiles.layoutManager = LinearLayoutManager(requireContext())
        binding.rvFiles.adapter = adapter

        binding.btnUp.setOnClickListener {
            if (currentPath != "/") {
                val parent = currentPath.substringBeforeLast('/')
                currentPath = if (parent.isEmpty()) "/" else parent
                loadDirectory(currentPath)
            }
        }

        binding.btnUpload.setOnClickListener {
            loadDirectory(currentPath)
        }
        binding.btnRootSlash.setOnClickListener {
            currentPath = "/"
            loadDirectory(currentPath)
        }
        binding.btnRootSdcard.setOnClickListener {
            currentPath = "/sdcard"
            loadDirectory(currentPath)
        }
        binding.btnRootStorage.setOnClickListener {
            currentPath = "/storage"
            loadDirectory(currentPath)
        }
        binding.btnRootTmp.setOnClickListener {
            currentPath = "/data/local/tmp"
            loadDirectory(currentPath)
        }

        loadDirectory(currentPath)
    }

    private fun parseLsLine(rawLine: String): FileEntry? {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("total ", ignoreCase = true)) return null
        val firstChar = line[0]
        if (firstChar !in charArrayOf('d', '-', 'l', 'c', 'b', 'p', 's')) return null

        val parts = line.split(Regex("\\s+"))
        if (parts.size < 4) return null
        val perms = parts[0]
        val isDir = perms.startsWith("d")
        val isLink = perms.startsWith("l")

        // Find time token (HH:MM) or date token (YYYY-MM-DD) to locate the filename reliably
        // across both toybox (8 cols) and toolbox (6-7 cols).
        val timeRegex = Regex("^\\d{2}:\\d{2}$")
        val dateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        var nameStartIdx = -1
        for (i in 1 until parts.size) {
            if (timeRegex.matches(parts[i])) {
                nameStartIdx = i + 1
                break
            }
        }
        if (nameStartIdx == -1) {
            for (i in 1 until parts.size) {
                if (dateRegex.matches(parts[i])) {
                    nameStartIdx = i + 1
                    break
                }
            }
        }
        if (nameStartIdx <= 0 || nameStartIdx >= parts.size) {
            nameStartIdx = parts.size - 1
        }

        // Reconstruct filename preserving spaces
        var rawName = parts.subList(nameStartIdx, parts.size).joinToString(" ")
        if (isLink && rawName.contains(" -> ")) {
            rawName = rawName.substringBefore(" -> ").trim()
        }
        if (rawName == "." || rawName == ".." || rawName.isEmpty()) return null

        // Look backwards from nameStartIdx for numeric size
        var sizeStr = if (isDir) "DIR" else if (isLink) "LINK" else "0"
        for (i in (nameStartIdx - 1) downTo 1) {
            if (parts[i].all { it.isDigit() }) {
                sizeStr = "${parts[i]} B"
                break
            }
        }

        return FileEntry(
            name = rawName,
            isDirectory = isDir,
            isSymlink = isLink,
            permissions = perms,
            size = sizeStr
        )
    }

    private fun loadDirectory(path: String) {
        if (_binding == null) return
        binding.tvCurrentPath.text = path
        binding.tvEmptyFiles.visibility = View.GONE

        val dirArg = if (path.endsWith("/")) path else "$path/"
        lifecycleScope.launch {
            var res = AdbEngine.shell("ls -la \"$dirArg\" 2>&1")
            if (_binding == null) return@launch

            val parsed = res.lines().mapNotNull { parseLsLine(it) }
                .sortedWith(compareBy<FileEntry>({ !(it.isDirectory || it.isSymlink) }, { it.name.lowercase() }))

            fileList.clear()
            fileList.addAll(parsed)
            adapter.notifyDataSetChanged()

            if (fileList.isEmpty()) {
                binding.tvEmptyFiles.visibility = View.VISIBLE
                binding.tvEmptyFiles.text = when {
                    res.contains("Permission denied", ignoreCase = true) -> "Permission denied for $path"
                    res.contains("Not a directory", ignoreCase = true) -> "Not a directory: $path"
                    res.startsWith("Error:", ignoreCase = true) -> res
                    else -> "Empty directory ($path)"
                }
            } else {
                binding.tvEmptyFiles.visibility = View.GONE
            }
        }
    }

    private fun showFileOptions(entry: FileEntry) {
        val fullPath = if (currentPath == "/") "/${entry.name}" else "$currentPath/${entry.name}"
        val options = arrayOf("Download (Pull)", "Delete")
        AlertDialog.Builder(requireContext())
            .setTitle(entry.name)
            .setItems(options) { _, which ->
                lifecycleScope.launch {
                    when (which) {
                        0 -> {
                            val local = "/sdcard/Download/${entry.name}"
                            val ok = AdbEngine.pull(fullPath, local)
                            val msg = if (ok) "Saved to $local" else "Pull failed for ${entry.name}"
                            if (context != null) Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                        }
                        1 -> {
                            AdbEngine.shell("rm -rf \"$fullPath\"")
                            loadDirectory(currentPath)
                        }
                    }
                }
            }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    inner class FilesAdapter(
        private val items: List<FileEntry>,
        private val onClick: (FileEntry) -> Unit
    ) : RecyclerView.Adapter<FilesAdapter.ViewHolder>() {

        inner class ViewHolder(val b: ItemFileBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemFileBinding.inflate(layoutInflater, parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.b.tvFileName.text = item.name
            holder.b.tvFileIcon.text = when {
                item.isDirectory -> "📁"
                item.isSymlink -> "🔗"
                else -> "📄"
            }
            holder.b.tvFileInfo.text = "${item.size} | ${item.permissions}"
            holder.itemView.setOnClickListener { onClick(item) }
        }
    }
}
