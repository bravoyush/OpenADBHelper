package com.github.adbhelper.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DeviceMetrics(
    val model: String = "Unknown",
    val androidVersion: String = "Unknown",
    val cpuAbi: String = "Unknown",
    val resolution: String = "Unknown",
    val density: String = "Unknown",
    val batteryPct: Int = 0,
    val batteryTemp: Float = 0f,
    val batteryVolt: Int = 0,
    val ramUsedMb: Long = 0,
    val ramTotalMb: Long = 0,
    val storageUsedGb: Double = 0.0,
    val storageTotalGb: Double = 0.0
)

object DeviceMonitor {

    suspend fun queryMetrics(): DeviceMetrics = withContext(Dispatchers.IO) {
        val model = AdbEngine.shell("getprop ro.product.model").trim()
        val version = AdbEngine.shell("getprop ro.build.version.release").trim()
        val abi = AdbEngine.shell("getprop ro.product.cpu.abi").trim()
        val wmSize = AdbEngine.shell("wm size").replace("Physical size:", "").trim()
        val wmDensity = AdbEngine.shell("wm density").replace("Physical density:", "").trim()

        // Battery
        val batteryDump = AdbEngine.shell("dumpsys battery")
        var batteryLevel = 0
        var batteryTemp = 0f
        var batteryVolt = 0
        batteryDump.lines().forEach { line ->
            val clean = line.trim()
            when {
                clean.startsWith("level:") -> batteryLevel = clean.substringAfter(":").trim().toIntOrNull() ?: 0
                clean.startsWith("temperature:") -> batteryTemp = (clean.substringAfter(":").trim().toFloatOrNull() ?: 0f) / 10f
                clean.startsWith("voltage:") -> batteryVolt = clean.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }

        // Memory
        val meminfo = AdbEngine.shell("cat /proc/meminfo")
        var memTotalKb = 0L
        var memAvailableKb = 0L
        meminfo.lines().forEach { line ->
            val parts = line.split("\\s+".toRegex())
            if (parts.size >= 2) {
                if (parts[0] == "MemTotal:") memTotalKb = parts[1].toLongOrNull() ?: 0L
                if (parts[0] == "MemAvailable:" || parts[0] == "MemFree:") {
                    if (memAvailableKb == 0L) memAvailableKb = parts[1].toLongOrNull() ?: 0L
                }
            }
        }
        val ramTotalMb = memTotalKb / 1024
        val ramUsedMb = (memTotalKb - memAvailableKb) / 1024

        // Storage (/data)
        val df = AdbEngine.shell("df -h /data")
        var storageTotalGb = 0.0
        var storageUsedGb = 0.0
        val dfLines = df.lines()
        if (dfLines.size >= 2) {
            val tokens = dfLines[1].split("\\s+".toRegex())
            if (tokens.size >= 4) {
                storageTotalGb = parseGb(tokens[1])
                storageUsedGb = parseGb(tokens[2])
            }
        }

        DeviceMetrics(
            model = model.ifEmpty { "Android Device" },
            androidVersion = version,
            cpuAbi = abi,
            resolution = wmSize,
            density = wmDensity,
            batteryPct = batteryLevel,
            batteryTemp = batteryTemp,
            batteryVolt = batteryVolt,
            ramUsedMb = ramUsedMb,
            ramTotalMb = ramTotalMb,
            storageUsedGb = storageUsedGb,
            storageTotalGb = storageTotalGb
        )
    }

    private fun parseGb(s: String): Double {
        val clean = s.trim().uppercase()
        val num = clean.filter { it.isDigit() || it == '.' }.toDoubleOrNull() ?: 0.0
        return when {
            clean.endsWith("G") -> num
            clean.endsWith("M") -> num / 1024.0
            clean.endsWith("T") -> num * 1024.0
            clean.endsWith("K") -> num / (1024.0 * 1024.0)
            else -> num
        }
    }
}
