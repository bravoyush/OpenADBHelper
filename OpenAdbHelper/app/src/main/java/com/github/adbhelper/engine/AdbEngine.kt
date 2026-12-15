package com.github.adbhelper.engine

import android.content.Context
import android.os.Build
import com.github.adbhelper.AdbHelperApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object AdbEngine {

    private val context: Context get() = AdbHelperApplication.instance
    private val resolvedAdbFile: File by lazy {
        val nativeLib = File(context.applicationInfo.nativeLibraryDir, "libadb.so")
        if (nativeLib.exists() && canExecuteBinary(nativeLib)) {
            nativeLib
        } else {
            AdbHelperApplication.instance.ensureAssetExtracted("adb", executable = true)
        }
    }
    private val resolvedFastbootFile: File by lazy {
        val nativeLib = File(context.applicationInfo.nativeLibraryDir, "libfastboot.so")
        if (nativeLib.exists() && canExecuteBinary(nativeLib, "--version")) {
            nativeLib
        } else {
            AdbHelperApplication.instance.ensureAssetExtracted("fastboot", executable = true)
        }
    }
    val adbFile: File get() = resolvedAdbFile
    val fastbootFile: File get() = resolvedFastbootFile

    private fun canExecuteBinary(bin: File, arg: String = "version"): Boolean {
        return try {
            val p = ProcessBuilder(bin.absolutePath, arg)
                .redirectErrorStream(true)
                .start()
            waitForCompat(p, 2000L)
            val out = p.inputStream.bufferedReader().readText()
            p.exitValue() == 0 && !out.contains("CANNOT LINK EXECUTABLE", ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }
    val scrcpyV1File: File get() = File(context.filesDir, "scrcpy_server_v1.jar")
    val scrcpyV5File: File get() = File(context.filesDir, "scrcpy_server_v5.jar")
    val appHelperFile: File get() = File(context.filesDir, "app_helper.jar")

    var currentTarget: String = ""
    val isUsbMode: Boolean get() = currentTarget == "usb"
    @Volatile var lastPushError: String = ""
    @Volatile private var activeConnectProcess: Process? = null
    @Volatile private var keyLabelChecked = false
    @Volatile private var serverStarted = false
    @Volatile private var daemonProcess: Process? = null
    private val serverStartLock = Any()
    private val deviceNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun destroyProcessCompat(p: Process?) {
        if (p == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.destroyForcibly()
            } else {
                p.destroy()
            }
        } catch (_: Throwable) {
            try { p.destroy() } catch (_: Throwable) {}
        }
    }

    private fun waitForCompat(p: Process, timeoutMs: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            } else {
                val waiter = Thread {
                    try { p.waitFor() } catch (_: Throwable) {}
                }.apply { isDaemon = true; start() }
                waiter.join(timeoutMs)
            }
        } catch (_: Throwable) {}
    }

    fun cancelPendingConnection() {
        destroyProcessCompat(activeConnectProcess)
        activeConnectProcess = null
        UsbAdbEngine.disconnect()
    }

    suspend fun connectUsb(): Pair<Boolean, String> {
        val (success, msg) = UsbAdbEngine.connect(context)
        if (success) {
            currentTarget = "usb"
            context.getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
                .edit().putString("last_target", "usb").apply()
        }
        return Pair(success, msg)
    }

    private fun configureAdbEnv(pb: ProcessBuilder) {
        pb.directory(context.filesDir)
        pb.redirectErrorStream(true)
        val env = pb.environment()
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        env["ANDROID_ADB_SERVER_PORT"] = "5038"
        env["ADB_MDNS"] = "0"
        env["ADB_MDNS_OPENSCREEN"] = "0"
    }

    private fun isProcessAlive(p: Process?): Boolean {
        if (p == null) return false
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun isLocalAdbPortOpen(): Boolean {
        return try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", 5038), 150)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun killWedgedServer() {
        serverStarted = false
        destroyProcessCompat(daemonProcess)
        daemonProcess = null
        try {
            val pb = ProcessBuilder(listOf(adbFile.absolutePath, "kill-server"))
            configureAdbEnv(pb)
            val p = pb.start()
            waitForCompat(p, 1000L)
            destroyProcessCompat(p)
        } catch (_: Throwable) {}

        // If the daemon is wedged, `adb kill-server` also hangs. Kill any own-UID adb fork-server via /proc.
        try {
            val myPid = android.os.Process.myPid()
            File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                try {
                    val cmdlineFile = File(dir, "cmdline")
                    if (!cmdlineFile.canRead()) return@forEach
                    val cmdline = cmdlineFile.readText().replace('\u0000', ' ')
                    if (cmdline.contains("fork-server") || (cmdline.contains("adb") && cmdline.contains("5038"))) {
                        android.os.Process.killProcess(pid)
                    }
                } catch (_: Exception) {}
            }
            Thread.sleep(150)
        } catch (_: Exception) {}
    }

    private fun startNodaemonServer(): Process? {
        return try {
            val pb = ProcessBuilder(listOf(adbFile.absolutePath, "-P", "5038", "nodaemon", "server"))
            configureAdbEnv(pb)
            val p = pb.start()
            Thread {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        while (r.readLine() != null) {}
                    }
                } catch (_: Throwable) {}
            }.apply { isDaemon = true; name = "AdbDaemonDrain"; start() }

            val deadline = System.currentTimeMillis() + 4000L
            while (System.currentTimeMillis() < deadline) {
                if (!isProcessAlive(p)) break
                if (isLocalAdbPortOpen()) return p
                Thread.sleep(50)
            }
            if (isProcessAlive(p) && isLocalAdbPortOpen()) return p
            destroyProcessCompat(p)
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureDaemonRunning() {
        if (serverStarted && (isProcessAlive(daemonProcess) || (daemonProcess == null && isLocalAdbPortOpen()))) {
            return
        }
        synchronized(serverStartLock) {
            if (serverStarted && (isProcessAlive(daemonProcess) || (daemonProcess == null && isLocalAdbPortOpen()))) {
                return
            }
            try {
                // Replace any leftover orphan (ppid=1) daemon so OEM LMKs (e.g. ColorOS)
                // don't kill it mid-stream as an untracked foreground orphan.
                if (daemonProcess == null && isLocalAdbPortOpen()) {
                    killWedgedServer()
                }
                var p = startNodaemonServer()
                if (p == null) {
                    killWedgedServer()
                    p = startNodaemonServer()
                }
                if (p != null) {
                    daemonProcess = p
                    serverStarted = true
                    return
                }

                // Fallback to standard start-server if nodaemon server is unsupported
                val startLog = File(context.cacheDir, "adb_start.log")
                val pb = ProcessBuilder(listOf(adbFile.absolutePath, "start-server"))
                configureAdbEnv(pb)
                pb.redirectOutput(startLog)
                val sp = pb.start()
                waitForCompat(sp, 10000L)
                val out = try { if (startLog.exists()) startLog.readText() else "" } catch (_: Throwable) { "" }
                if (out.contains("Address already in use", ignoreCase = true) ||
                    out.contains("failed to start daemon", ignoreCase = true)
                ) {
                    killWedgedServer()
                    val sp2 = pb.start()
                    waitForCompat(sp2, 10000L)
                }
                serverStarted = true
            } catch (_: Throwable) {}
        }
    }

    private fun ensureAdbKeyLabel() {
        if (keyLabelChecked) return
        try {
            val androidDir = File(context.filesDir, ".android")
            val pubFile = File(androidDir, "adbkey.pub")
            if (pubFile.exists()) {
                val content = pubFile.readText().trim()
                val spaceIdx = content.indexOf(' ')
                if (spaceIdx > 0) {
                    val keyPart = content.substring(0, spaceIdx)
                    val currentComment = content.substring(spaceIdx + 1).trim()
                    if (currentComment != "ADB Helper") {
                        pubFile.writeText("$keyPart ADB Helper\n")
                    }
                }
                keyLabelChecked = true
            }
        } catch (_: Exception) {}
    }

    suspend fun executeRaw(cmdList: List<String>, timeoutSec: Long = 25, trackAsConnect: Boolean = false): String = withContext(Dispatchers.IO) {
        val subCmd = cmdList.getOrNull(1)
        if (subCmd != "kill-server" && subCmd != "start-server" && subCmd != "version") {
            ensureDaemonRunning()
        }
        var process: Process? = null
        var timedOut = false
        var watchdog: Thread? = null
        try {
            val pb = ProcessBuilder(cmdList)
            configureAdbEnv(pb)
            process = pb.start()
            if (trackAsConnect) activeConnectProcess = process
            val p = process
            if (timeoutSec > 0) {
                watchdog = Thread {
                    try {
                        Thread.sleep(timeoutSec * 1000L)
                        timedOut = true
                        destroyProcessCompat(p)
                    } catch (_: InterruptedException) {}
                }.apply { isDaemon = true; start() }
            }
            val reader = BufferedReader(InputStreamReader(p.inputStream))
            val output = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                output.append(line).append("\n")
            }
            p.waitFor()
            watchdog?.interrupt()
            if (trackAsConnect && activeConnectProcess === p) activeConnectProcess = null
            if (timedOut) {
                killWedgedServer()
                "Error: ADB command timed out (${timeoutSec}s)"
            } else output.toString().trim()
        } catch (e: Throwable) {
            watchdog?.interrupt()
            if (trackAsConnect && activeConnectProcess === process) activeConnectProcess = null
            destroyProcessCompat(process)
            if (timedOut) {
                killWedgedServer()
                "Error: ADB command timed out (${timeoutSec}s)"
            } else "Error: ${e.message}"
        }
    }

    suspend fun executeRaw(command: String): String {
        return executeRaw(command.split("\\s+".toRegex()).filter { it.isNotEmpty() })
    }

    suspend fun adb(vararg args: String, timeoutSec: Long = 25): String {
        val cmd = mutableListOf(adbFile.absolutePath)
        cmd.addAll(args)
        return executeRaw(cmd, timeoutSec = timeoutSec)
    }

    suspend fun adbTarget(vararg args: String): String {
        if (isUsbMode) {
            if (!UsbAdbEngine.isConnected) {
                val (ok, err) = UsbAdbEngine.connect(context)
                if (!ok) return "Error: $err"
            }
            return when (args.firstOrNull()) {
                "shell" -> UsbAdbEngine.shell(args.drop(1).joinToString(" "), timeoutSec = 25)
                "forward" -> if (args.size >= 3) UsbAdbEngine.forward(args[1], args[2]) else "Error: invalid forward args"
                "tcpip" -> UsbAdbEngine.tcpip(args.getOrNull(1)?.toIntOrNull() ?: 5555)
                "push" -> if (args.size >= 3 && UsbAdbEngine.push(args[1], args[2])) "pushed" else "failed"
                "pull" -> if (args.size >= 3 && UsbAdbEngine.pull(args[1], args[2])) "pulled" else "failed"
                else -> "Error: unsupported USB command ${args.firstOrNull()}"
            }
        }
        val cmd = mutableListOf(adbFile.absolutePath)
        if (currentTarget.isNotEmpty()) {
            cmd.add("-s")
            cmd.add(currentTarget)
        }
        cmd.addAll(args)
        var res = executeRaw(cmd, timeoutSec = 25)
        if (currentTarget.contains(":") &&
            (res.contains("not found", ignoreCase = true) ||
                res.contains("device offline", ignoreCase = true) ||
                res.contains("protocol fault", ignoreCase = true))
        ) {
            if (res.contains("protocol fault", ignoreCase = true)) {
                killWedgedServer()
                ensureDaemonRunning()
            }
            val reconnected = executeRaw(listOf(adbFile.absolutePath, "connect", currentTarget), timeoutSec = 10)
            if (reconnected.contains("connected", ignoreCase = true)) {
                res = executeRaw(cmd, timeoutSec = 25)
            }
        }
        return res
    }

    suspend fun adbTargetLongRunning(vararg args: String): String {
        if (isUsbMode) {
            if (!UsbAdbEngine.isConnected) {
                val (ok, err) = UsbAdbEngine.connect(context)
                if (!ok) return "Error: $err"
            }
            return if (args.firstOrNull() == "shell") {
                UsbAdbEngine.shell(args.drop(1).joinToString(" "), timeoutSec = 0)
            } else {
                "Error: unsupported USB long-running command"
            }
        }
        val cmd = mutableListOf(adbFile.absolutePath)
        if (currentTarget.isNotEmpty()) {
            cmd.add("-s")
            cmd.add(currentTarget)
        }
        cmd.addAll(args)
        var res = executeRaw(cmd, timeoutSec = 0)
        if (currentTarget.contains(":") &&
            (res.contains("not found", ignoreCase = true) || res.contains("device offline", ignoreCase = true))
        ) {
            val reconnected = executeRaw(listOf(adbFile.absolutePath, "connect", currentTarget), timeoutSec = 10)
            if (reconnected.contains("connected", ignoreCase = true)) {
                res = executeRaw(cmd, timeoutSec = 0)
            }
        }
        return res
    }

    suspend fun shell(cmd: String): String {
        return adbTarget("shell", cmd)
    }

    suspend fun connect(ipPort: String): Pair<Boolean, String> {
        val target = if (ipPort.contains(":")) ipPort else "$ipPort:5555"
        withContext(Dispatchers.IO) { ensureAdbKeyLabel() }
        var res = executeRaw(listOf(adbFile.absolutePath, "connect", target), timeoutSec = 30, trackAsConnect = true)
        var success = res.contains("connected to", ignoreCase = true) || res.contains("already connected", ignoreCase = true)
        if (!success && !res.contains("timed out", ignoreCase = true)) {
            executeRaw(listOf(adbFile.absolutePath, "disconnect", target), timeoutSec = 5)
            res = executeRaw(listOf(adbFile.absolutePath, "connect", target), timeoutSec = 30, trackAsConnect = true)
            success = res.contains("connected to", ignoreCase = true) || res.contains("already connected", ignoreCase = true)
        }
        if (success) {
            currentTarget = target
            context.getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
                .edit().putString("last_target", target).apply()
            withContext(Dispatchers.IO) { ensureAdbKeyLabel() }
        }
        return Pair(success, res)
    }

    suspend fun pair(ipPort: String, code: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        ensureDaemonRunning()
        ensureAdbKeyLabel()
        var process: Process? = null
        var timedOut = false
        var watchdog: Thread? = null
        try {
            val pb = ProcessBuilder(listOf(adbFile.absolutePath, "pair", ipPort))
            configureAdbEnv(pb)
            process = pb.start()
            activeConnectProcess = process
            val p = process

            watchdog = Thread {
                try {
                    Thread.sleep(30_000L)
                    timedOut = true
                    destroyProcessCompat(p)
                } catch (_: InterruptedException) {}
            }.apply { isDaemon = true; start() }

            try {
                p.outputStream.bufferedWriter().use { writer ->
                    writer.write(code)
                    writer.newLine()
                    writer.flush()
                }
            } catch (_: Throwable) {}

            val reader = BufferedReader(InputStreamReader(p.inputStream))
            val output = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                output.append(line).append("\n")
            }
            p.waitFor()
            watchdog.interrupt()
            if (activeConnectProcess === p) activeConnectProcess = null
            val result = if (timedOut) {
                killWedgedServer()
                "Pairing timed out (30s)"
            } else output.toString().trim()
            val success = result.contains("successfully paired", ignoreCase = true)
            Pair(success, result.ifBlank { "Pairing failed" })
        } catch (e: Throwable) {
            watchdog?.interrupt()
            if (activeConnectProcess === process) activeConnectProcess = null
            destroyProcessCompat(process)
            if (timedOut) killWedgedServer()
            Pair(false, if (timedOut) "Pairing timed out (30s)" else "Pairing error: ${e.message}")
        }
    }

    suspend fun disconnect(): String {
        if (isUsbMode) {
            UsbAdbEngine.disconnect()
            currentTarget = ""
            return "USB disconnected"
        }
        val res = adb("disconnect", currentTarget)
        currentTarget = ""
        return res
    }

    suspend fun disconnect(target: String): String {
        if (target == "usb") {
            UsbAdbEngine.disconnect()
            if (currentTarget == "usb") currentTarget = ""
            return "USB disconnected"
        }
        val res = adb("disconnect", target)
        if (currentTarget == target) {
            currentTarget = ""
        }
        return res
    }

    suspend fun switchTo5555(ipPort: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val ipOnly = ipPort.substringBefore(":")
        try {
            adbTarget("tcpip", "5555")
            Thread.sleep(1200)
            adb("disconnect", ipPort)
            val res = adb("connect", "$ipOnly:5555")
            val success = res.contains("connected to", ignoreCase = true) || res.contains("already connected", ignoreCase = true)
            if (success) {
                currentTarget = "$ipOnly:5555"
            }
            Pair(success, res)
        } catch (e: Exception) {
            Pair(false, e.message ?: "Failed switching to 5555")
        }
    }

    suspend fun adbForTarget(target: String, vararg args: String): String {
        if (target == "usb") {
            if (!UsbAdbEngine.isConnected) {
                val (ok, err) = UsbAdbEngine.connect(context)
                if (!ok) return "Error: $err"
            }
            return when (args.firstOrNull()) {
                "shell" -> UsbAdbEngine.shell(args.drop(1).joinToString(" "), timeoutSec = 10)
                else -> "Error: unsupported USB command"
            }
        }
        val cmd = mutableListOf(adbFile.absolutePath, "-s", target)
        cmd.addAll(args)
        return executeRaw(cmd, timeoutSec = 10)
    }

    fun getCachedDeviceName(target: String): String? = deviceNameCache[target]

    suspend fun getDeviceDisplayName(target: String): String {
        deviceNameCache[target]?.let { return it }
        val market = adbForTarget(target, "shell", "getprop ro.product.marketname").trim()
        val model = adbForTarget(target, "shell", "getprop ro.product.model").trim()
        val name = when {
            market.isNotBlank() && !market.startsWith("Error:") -> market
            model.isNotBlank() && !model.startsWith("Error:") -> model
            target == "usb" -> "USB-C Device"
            else -> target
        }
        deviceNameCache[target] = name
        return name
    }

    suspend fun getDeviceList(): List<String> {
        val devices = mutableListOf<String>()
        if (UsbAdbEngine.isConnected) {
            devices.add("usb")
        }
        val res = adb("devices")
        res.lines().forEach { line ->
            val parts = line.split("\\s+".toRegex())
            if (parts.size >= 2 && parts[1] == "device") {
                val id = parts[0]
                if (!id.startsWith("emulator-") &&
                    !id.startsWith("127.0.0.1:") &&
                    !id.startsWith("localhost:") &&
                    !devices.contains(id)
                ) {
                    devices.add(id)
                }
            }
        }
        return devices
    }

    suspend fun push(localPath: String, remotePath: String): Boolean {
        val f = File(localPath)
        if (!f.exists() || f.length() == 0L) {
            lastPushError = "Local file missing: $localPath"
            return false
        }
        if (isUsbMode) {
            if (!UsbAdbEngine.isConnected) {
                val (ok, err) = UsbAdbEngine.connect(context)
                if (!ok) {
                    lastPushError = err
                    return false
                }
            }
            val ok = UsbAdbEngine.push(localPath, remotePath)
            lastPushError = if (ok) "" else "USB sync push failed (connected=${UsbAdbEngine.isConnected})"
            return ok
        }
        var res = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            res = adbTarget("push", localPath, remotePath)
            val ok = res.contains("pushed", ignoreCase = true) ||
                res.contains("bytes in", ignoreCase = true) ||
                res.contains("KB/s", ignoreCase = true) ||
                res.contains("MB/s", ignoreCase = true)
            if (ok) {
                lastPushError = ""
                return true
            }
        }
        // Fallback: chunked base64 write via `adbTarget("shell", ...)` (works even when adb sync/stdin fails)
        val b64Ok = withContext(Dispatchers.IO) {
            try {
                adbTarget("shell", "rm -f $remotePath")
                val rawBytes = f.readBytes()
                val chunkBytes = 18 * 1024 // multiple of 3 for clean base64 chunks (~24KB per shell arg)
                var offset = 0
                while (offset < rawBytes.size) {
                    val end = minOf(offset + chunkBytes, rawBytes.size)
                    val b64 = android.util.Base64.encodeToString(
                        rawBytes,
                        offset,
                        end - offset,
                        android.util.Base64.NO_WRAP
                    )
                    val out = adbTarget("shell", "printf '%s' '$b64' | base64 -d >> $remotePath")
                    if (out.contains("error:", ignoreCase = true) ||
                        out.contains("Permission denied", ignoreCase = true) ||
                        out.contains("not found", ignoreCase = true)
                    ) {
                        lastPushError = out.ifBlank { "base64 push chunk failed" }
                        return@withContext false
                    }
                    offset = end
                }
                val verify = adbTarget("shell", "ls -l $remotePath 2>/dev/null")
                if (verify.contains(f.length().toString())) {
                    lastPushError = ""
                    true
                } else {
                    lastPushError = "Push verify size mismatch: $verify"
                    false
                }
            } catch (e: Throwable) {
                lastPushError = res.ifBlank { e.message ?: "base64 push error" }
                false
            }
        }
        return b64Ok
    }

    suspend fun pull(remotePath: String, localPath: String): Boolean {
        if (isUsbMode) return UsbAdbEngine.pull(remotePath, localPath)
        val res = adbTarget("pull", remotePath, localPath)
        return !res.contains("error:", ignoreCase = true) && !res.contains("failed", ignoreCase = true)
    }
}
