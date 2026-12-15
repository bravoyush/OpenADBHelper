package com.github.adbhelper.engine

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ScrcpySession(val localPort: Int) {

    companion object {
        private const val TAG = "ScrcpySession"
        fun nextPort(): Int {
            return try {
                java.net.ServerSocket(0).use { it.localPort }
            } catch (_: Exception) {
                27200 + kotlin.random.Random.nextInt(100, 999)
            }
        }
    }

    var controlSocket: Socket? = null
    var videoSocket: Socket? = null
    var videoWidth: Int = 720
    var videoHeight: Int = 1280
    @Volatile var isActive: Boolean = false
        private set
    @Volatile private var isStopped: Boolean = false

    private val controlExecutor = Executors.newSingleThreadExecutor()

    private fun executeControl(block: () -> Unit) {
        if (!isActive || isStopped || controlExecutor.isShutdown) return
        try {
            controlExecutor.execute {
                if (!isActive || isStopped) return@execute
                try {
                    block()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    suspend fun startVirtualApp(
        newDisplaySpec: String,
        startAppPkg: String,
        maxSize: Int = 720,
        bitRate: Int = 4_000_000,
        flexDisplay: Boolean = true
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val remoteServerPath = "/data/local/tmp/scrcpy_server.jar"
            val localServer = com.github.adbhelper.AdbHelperApplication.instance.ensureAssetExtracted("scrcpy_server_v5.jar")
            val remoteSizeStr = AdbEngine.shell("ls -l $remoteServerPath 2>/dev/null").trim()
            val expectedSize = localServer.length().toString()
            val pushed = if (remoteSizeStr.contains(expectedSize)) {
                true
            } else {
                try { AdbEngine.shell("rm -f $remoteServerPath 2>/dev/null || true") } catch (_: Exception) {}
                AdbEngine.push(localServer.absolutePath, remoteServerPath)
            }
            if (!pushed) {
                return@withContext Pair(false, "Failed to push scrcpy server: ${AdbEngine.lastPushError}")
            }

            val scid = String.format("%08x", kotlin.random.Random.nextInt(0x10000000, 0x7FFFFFFF))
            val abstractSocket = "localabstract:scrcpy_$scid"

            AdbEngine.adbTarget("forward", "tcp:$localPort", abstractSocket)

            val prefs = com.github.adbhelper.AdbHelperApplication.instance
                .getSharedPreferences("adb_helper_prefs", android.content.Context.MODE_PRIVATE)
            val perfMode = prefs.getString("remote_perf_mode", "Standard") ?: "Standard"
            val maxFps = prefs.getString("remote_max_fps", "Auto") ?: "Auto"
            val isGamingMode = perfMode.startsWith("Ultra-Fast")
            val isLowLatency = perfMode != "Standard"
            val effMaxSize = if (isGamingMode && (maxSize == 0 || maxSize > 720)) 720 else maxSize
            val effBitRate = if (isGamingMode && bitRate > 5_000_000) 5_000_000 else bitRate

            val isMainDisplayMirror = newDisplaySpec == "main" || (newDisplaySpec.isEmpty() && startAppPkg.isEmpty())
            val nd = when {
                isMainDisplayMirror -> ""
                newDisplaySpec == "auto" || newDisplaySpec.isEmpty() -> "new_display="
                else -> "new_display=$newDisplaySpec"
            }
            val sizeArg = if (!flexDisplay && effMaxSize > 0) "$nd max_size=$effMaxSize".trim() else nd
            val flexArg = if (flexDisplay && !isMainDisplayMirror) "flex_display=true" else ""
            val fpsArg = if (maxFps != "Auto" && maxFps.toIntOrNull() != null) "max_fps=$maxFps" else ""
            val codecOptsArg = if (isLowLatency) "video_codec_options=priority=0" else ""
            val serverCmd = listOf(
                "CLASSPATH=$remoteServerPath app_process / com.genymobile.scrcpy.Server 5.0.1",
                "scid=$scid cleanup=false audio=false control=true tunnel_forward=true",
                sizeArg,
                flexArg,
                "video_bit_rate=$effBitRate",
                fpsArg,
                codecOptsArg,
                "send_dummy_byte=false send_device_meta=false send_frame_meta=true stay_awake=true"
            ).filter { it.isNotEmpty() }.joinToString(" ")

            Log.d(TAG, "Starting multi-stream session on port $localPort: $serverCmd")

            val serverEarlyError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val res = AdbEngine.adbTargetLongRunning("shell", serverCmd)
                    if (res.isNotBlank()) {
                        Log.w(TAG, "Server exited for port $localPort: $res")
                        serverEarlyError.set(res)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Server ended for port $localPort", e)
                    serverEarlyError.set(e.message)
                }
            }

            Thread.sleep(500)
            var connected = false
            for (retry in 1..25) {
                if (isStopped) break
                val earlyErr = serverEarlyError.get()
                if (earlyErr != null) {
                    return@withContext Pair(false, "Server exited: $earlyErr")
                }
                var s: Socket? = null
                var cs: Socket? = null
                try {
                    s = Socket("127.0.0.1", localPort)
                    s.tcpNoDelay = true
                    s.soTimeout = 3000

                    cs = Socket("127.0.0.1", localPort)
                    cs.tcpNoDelay = true

                    val dis = DataInputStream(s.getInputStream())
                    val codecId = dis.readInt()
                    val flags = dis.readInt()
                    val vw = dis.readInt()
                    val vh = dis.readInt()
                    if (vw > 0 && vh > 0) {
                        videoWidth = vw
                        videoHeight = vh
                    }
                    Log.d(TAG, "Session $localPort meta (attempt $retry): codec=0x${Integer.toHexString(codecId)}, flags=0x${Integer.toHexString(flags)}, size=${videoWidth}x${videoHeight}")

                    if (isStopped) {
                        try { s.close() } catch (_: Exception) {}
                        try { cs.close() } catch (_: Exception) {}
                        break
                    }
                    s.soTimeout = 0
                    videoSocket = s
                    controlSocket = cs
                    connected = true
                    isActive = true
                    break
                } catch (e: Exception) {
                    try { s?.close() } catch (_: Exception) {}
                    try { cs?.close() } catch (_: Exception) {}
                    Thread.sleep(300)
                }
            }

            if (!connected) {
                val extra = serverEarlyError.get()?.let { " ($it)" } ?: ""
                return@withContext Pair(false, "Could not connect to virtual display on port $localPort$extra")
            }

            if (startAppPkg.isNotEmpty()) {
                startApp(startAppPkg)
            }

            Pair(true, "OK")
        } catch (e: Exception) {
            Log.e(TAG, "startVirtualApp error", e)
            Pair(false, e.message ?: "Unknown error")
        }
    }

    fun startApp(packageName: String) {
        val out = controlSocket?.getOutputStream() ?: return
        val pkgBytes = packageName.toByteArray(Charsets.UTF_8)
        if (pkgBytes.size > 255) return
        val buf = ByteBuffer.allocate(2 + pkgBytes.size).apply {
            put(16.toByte())
            put(pkgBytes.size.toByte())
            put(pkgBytes)
        }.array()
        executeControl {
            out.write(buf)
            out.flush()
        }
    }

    fun sendTouchBatch(points: List<ScrcpyEngine.TouchPoint>) {
        val out = controlSocket?.getOutputStream() ?: return
        if (points.isEmpty() || videoWidth <= 0 || videoHeight <= 0) return

        val buf = ByteBuffer.allocate(32 * points.size).order(ByteOrder.BIG_ENDIAN)
        for (pt in points) {
            val clampedX = pt.x.coerceIn(0, videoWidth - 1)
            val clampedY = pt.y.coerceIn(0, videoHeight - 1)
            val pressure: Short = if (pt.action == 1) 0 else 0xFFFF.toShort()
            buf.put(2.toByte())
            buf.put(pt.action.toByte())
            buf.putLong(pt.pointerId)
            buf.putInt(clampedX)
            buf.putInt(clampedY)
            buf.putShort(videoWidth.toShort())
            buf.putShort(videoHeight.toShort())
            buf.putShort(pressure)
            buf.putInt(0)
            buf.putInt(0)
        }
        val bytes = buf.array()
        executeControl {
            out.write(bytes)
            out.flush()
        }
    }

    /**
     * Sends Scrcpy v5.0.1 TYPE_RESIZE_DISPLAY (type=21) to dynamically resize
     * the remote Virtual Display in real time (requires flex_display=true).
     */
    @Volatile var lastRequestedWidth: Int = 0
    @Volatile var lastRequestedHeight: Int = 0

    fun resizeDisplay(width: Int, height: Int) {
        val out = controlSocket?.getOutputStream() ?: return
        val alignedW = (width.coerceIn(240, 2560)) and 15.inv()
        val alignedH = (height.coerceIn(240, 2560)) and 15.inv()
        if (alignedW == lastRequestedWidth && alignedH == lastRequestedHeight) return
        lastRequestedWidth = alignedW
        lastRequestedHeight = alignedH

        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN).apply {
            put(21.toByte()) // TYPE_RESIZE_DISPLAY
            putShort(alignedW.toShort())
            putShort(alignedH.toShort())
        }.array()

        executeControl {
            out.write(buf)
            out.flush()
            Log.d(TAG, "Sent TYPE_RESIZE_DISPLAY: ${alignedW}x${alignedH}")
        }
    }

    fun sendKeycode(keyCode: Int) {
        val out = controlSocket?.getOutputStream() ?: return
        val buf = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
            put(0.toByte()); put(0.toByte()); putInt(keyCode); putInt(0); putInt(0)
            put(0.toByte()); put(1.toByte()); putInt(keyCode); putInt(0); putInt(0)
        }.array()
        executeControl {
            out.write(buf)
            out.flush()
        }
    }

    fun setDisplayPower(powerOn: Boolean) {
        val out = controlSocket?.getOutputStream() ?: return
        val bytes = byteArrayOf(10.toByte(), if (powerOn) 1.toByte() else 0.toByte())
        executeControl {
            out.write(bytes)
            out.flush()
        }
    }

    fun stop() {
        isStopped = true
        isActive = false
        try {
            videoSocket?.close()
            controlSocket?.close()
        } catch (_: Exception) {}
        videoSocket = null
        controlSocket = null
        CoroutineScope(Dispatchers.IO).launch {
            try {
                AdbEngine.adbTarget("forward", "--remove", "tcp:$localPort")
            } catch (_: Exception) {}
        }
        controlExecutor.shutdownNow()
    }
}
