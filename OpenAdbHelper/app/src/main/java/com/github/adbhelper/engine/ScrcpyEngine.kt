package com.github.adbhelper.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.github.adbhelper.AdbHelperApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

object ScrcpyEngine {
    private const val TAG = "ScrcpyEngine"
    @Volatile private var localPort: Int = 27184

    private fun allocateFreePort(): Int {
        return try {
            java.net.ServerSocket(0).use { it.localPort }
        } catch (_: Exception) {
            27300 + (kotlin.random.Random.nextInt(100, 999))
        }
    }

    var controlSocket: Socket? = null
    var videoSocket: Socket? = null
    var audioSocket: Socket? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var audioActive: Boolean = false
    var isUsingModern: Boolean = true
    var lastUsedAudio: Boolean = false
    var targetWidth: Int = 1080
    var targetHeight: Int = 1920

    fun isLowLatencyMode(): Boolean {
        val mode = AdbHelperApplication.instance
            .getSharedPreferences("adb_helper_prefs", android.content.Context.MODE_PRIVATE)
            .getString("remote_perf_mode", "Standard") ?: "Standard"
        return mode != "Standard"
    }
    @Volatile private var didOverrideSize = false
    @Volatile private var didOverrideDpi = false
    @Volatile private var didOverrideRotation = false
    @Volatile private var sessionGeneration = 0L

    suspend fun syncTargetOrientationToTablet(isTabletLandscape: Boolean, targetWmSize: String) = withContext(Dispatchers.IO) {
        val parts = targetWmSize.lowercase().split("x")
        val reqW = parts.getOrNull(0)?.trim()?.toIntOrNull()
        val reqH = parts.getOrNull(1)?.trim()?.toIntOrNull()
        val hasCustomSize = (reqW != null && reqH != null && targetWmSize != "Original")
        didOverrideRotation = true
        try {
            if (hasCustomSize && reqW != null && reqH != null) {
                // Keep phone at natural 0° and orient wm size to match tablet (works even on 0°-locked launchers)
                val big = maxOf(reqW, reqH)
                val small = minOf(reqW, reqH)
                val rot = if (isTabletLandscape) 1 else 0
                val naturalSize = "${small}x${big}"
                AdbEngine.shell("wm user-rotation lock $rot; wm size $naturalSize")
                didOverrideSize = true
                Thread.sleep(250)
                Log.d(TAG, "Synced custom wm size to $naturalSize (rot=$rot, tabletLandscape=$isTabletLandscape)")
            } else {
                val rot = if (isTabletLandscape) 1 else 0
                AdbEngine.shell("wm user-rotation lock $rot")
                Thread.sleep(250)
                Log.d(TAG, "Synced target phone rotation to $rot (tabletLandscape=$isTabletLandscape)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed syncing target rotation", e)
        }
    }

    private val controlExecutor = Executors.newSingleThreadExecutor()

    suspend fun startMirror(
        maxSize: Int = 1024,
        bitRate: Int = 12_000_000,
        turnScreenOff: Boolean = false,
        forceCompatMode: Boolean = false,
        targetWmSize: String = "Original",
        targetWmDpi: String = "Original",
        newDisplaySpec: String = "",
        startAppPkg: String = "",
        orientationPref: String = "Auto Rotate",
        forceNoAudio: Boolean = false
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val myGen = ++sessionGeneration
            val isVirtualDisplay = newDisplaySpec.isNotEmpty()
            // 0a. Apply temporary target display resolution / DPI override ONLY for main-screen mirroring
            didOverrideSize = false
            didOverrideDpi = false
            if (!isVirtualDisplay) {
                val overrideCmds = mutableListOf<String>()
                if (targetWmSize != "Original" && targetWmSize.contains("x", ignoreCase = true)) {
                    overrideCmds.add("wm size $targetWmSize")
                    didOverrideSize = true
                }
                if (targetWmDpi != "Original" && targetWmDpi.toIntOrNull() != null) {
                    overrideCmds.add("wm density $targetWmDpi")
                    didOverrideDpi = true
                }
                if (overrideCmds.isNotEmpty()) {
                    AdbEngine.shell(overrideCmds.joinToString("; "))
                    Log.d(TAG, "Applied display overrides: ${overrideCmds.joinToString("; ")}")
                    Thread.sleep(250)
                }
            }
            // Single batched query for SDK, release version, and wm size
            val infoOut = AdbEngine.shell("echo SDK:\$(getprop ro.build.version.sdk); echo REL:\$(getprop ro.build.version.release); wm size")
            if (infoOut.startsWith("Error:") ||
                infoOut.contains("cannot connect to daemon", ignoreCase = true) ||
                infoOut.contains("not found", ignoreCase = true) ||
                infoOut.contains("device offline", ignoreCase = true)
            ) {
                return@withContext Pair(false, infoOut.lines().lastOrNull { it.isNotBlank() } ?: "ADB shell failed")
            }
            var sdkInt = 0
            var releaseMajor = 0
            for (line in infoOut.lines()) {
                val t = line.trim()
                when {
                    t.startsWith("SDK:") -> sdkInt = t.removePrefix("SDK:").trim().toIntOrNull() ?: 0
                    t.startsWith("REL:") -> releaseMajor = t.removePrefix("REL:").trim().substringBefore(".").toIntOrNull() ?: 0
                    t.contains("x") && (t.contains("Physical size:", ignoreCase = true) || t.contains("Override size:", ignoreCase = true) || t.firstOrNull()?.isDigit() == true) -> {
                        val cleaned = t.substringAfter(":").trim()
                        val sizeParts = cleaned.split("x")
                        if (sizeParts.size >= 2) {
                            targetWidth = sizeParts[0].trim().toIntOrNull() ?: targetWidth
                            targetHeight = sizeParts[1].trim().toIntOrNull() ?: targetHeight
                        }
                    }
                }
            }
            if (sdkInt == 0 && releaseMajor == 0) {
                Log.w(TAG, "Batch info query returned unexpected output: '$infoOut'")
            }
            val apiVersion = if (releaseMajor > 0) releaseMajor else 11
            Log.d(TAG, "Target Android: $apiVersion (sdk=$sdkInt), wmSize: ${targetWidth}x${targetHeight}, compat: $forceCompatMode")

            isUsingModern = (if (sdkInt > 0) sdkInt >= 30 else apiVersion >= 11) && !forceCompatMode
            val remoteServerPath = "/data/local/tmp/scrcpy_server.jar"
            val assetName = if (isUsingModern) "scrcpy_server_v5.jar" else "scrcpy_server_v1.jar"
            val localServer = AdbHelperApplication.instance.ensureAssetExtracted(assetName)

            // 0. Do not kill other scrcpy/app_process sessions on target; each session uses a unique scid socket

            // 1. Push scrcpy server jar only if missing or size differs
            val remoteSizeStr = AdbEngine.shell("ls -l $remoteServerPath 2>/dev/null").trim()
            val expectedSize = localServer.length().toString()
            val pushed = if (remoteSizeStr.contains(expectedSize)) {
                Log.d(TAG, "Server jar already present on target ($expectedSize bytes), skipping push")
                true
            } else {
                try { AdbEngine.adbTarget("shell", "rm -f $remoteServerPath 2>/dev/null || true") } catch (_: Exception) {}
                val ok = AdbEngine.push(localServer.absolutePath, remoteServerPath)
                Log.d(TAG, "Pushed server jar to $remoteServerPath: $ok (${AdbEngine.lastPushError})")
                ok
            }
            if (!pushed) {
                val detail = AdbEngine.lastPushError.ifBlank { "check phone ADB connection" }
                return@withContext Pair(false, "Failed to push scrcpy server: $detail")
            }

            val scid = String.format("%08x", kotlin.random.Random.nextInt(0x10000000, 0x7FFFFFFF))
            val abstractSocket = if (isUsingModern) "localabstract:scrcpy_$scid" else "localabstract:scrcpy"

            // 2. Setup socket forward on a guaranteed-free local port
            val port = allocateFreePort()
            localPort = port
            val fwdRes = AdbEngine.adbTarget("forward", "tcp:$port", abstractSocket)
            Log.d(TAG, "Forward tcp:$port -> $abstractSocket: $fwdRes")

            // 3. Build command:
            // Keep codec_meta and frame_meta enabled so we get exact videoSize + clean frame boundaries!
            val prefs = AdbHelperApplication.instance
                .getSharedPreferences("adb_helper_prefs", android.content.Context.MODE_PRIVATE)
            val audioEnabled = prefs.getBoolean("remote_audio", false)
            val usbRawEnabled = AdbEngine.isUsbMode && prefs.getBoolean("remote_usb_raw", false)
            val perfMode = prefs.getString("remote_perf_mode", "Standard") ?: "Standard"
            val maxFps = prefs.getString("remote_max_fps", "Auto") ?: "Auto"
            val wantAudio = !forceNoAudio && isUsingModern && (audioEnabled || usbRawEnabled) && apiVersion >= 11
            lastUsedAudio = wantAudio

            val isGamingMode = !usbRawEnabled && perfMode.startsWith("Ultra-Fast")
            val isLowLatency = usbRawEnabled || perfMode != "Standard"
            val effMaxSize = when {
                usbRawEnabled -> 0
                isGamingMode && (maxSize == 0 || maxSize > 720) -> 720
                else -> maxSize
            }
            val effBitRate = when {
                usbRawEnabled -> 24_000_000
                isGamingMode && bitRate > 6_000_000 -> 6_000_000
                else -> bitRate
            }

            val serverCmd = if (isUsingModern) {
                val displayArg = if (isVirtualDisplay) {
                    val nd = if (newDisplaySpec == "auto") "new_display=" else "new_display=$newDisplaySpec"
                    if (effMaxSize > 0) "$nd max_size=$effMaxSize" else nd
                } else {
                    "max_size=$effMaxSize"
                }
                val audioArg = if (wantAudio) "audio=true audio_codec=raw" else "audio=false"
                val fpsArg = if (maxFps != "Auto" && maxFps.toIntOrNull() != null) "max_fps=$maxFps" else ""
                val codecOptsArg = if (isLowLatency) "video_codec_options=priority=0" else ""
                listOf(
                    "CLASSPATH=$remoteServerPath app_process / com.genymobile.scrcpy.Server 5.0.1",
                    "scid=$scid cleanup=false $audioArg control=true tunnel_forward=true",
                    displayArg,
                    "video_bit_rate=$effBitRate",
                    fpsArg,
                    codecOptsArg,
                    "send_dummy_byte=false send_device_meta=false send_frame_meta=true stay_awake=true"
                ).filter { it.isNotEmpty() }.joinToString(" ")
            } else {
                "CLASSPATH=$remoteServerPath app_process / com.genymobile.scrcpy.Server 1.18 $effMaxSize $effBitRate 0 -1 false - true true 0 false true - -"
            }

            Log.d(TAG, "Starting server: $serverCmd")

            // 4. Start scrcpy server asynchronously
            val serverEarlyError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val res = AdbEngine.adbTargetLongRunning("shell", serverCmd)
                    if (res.isNotBlank()) {
                        Log.w(TAG, "Server exited: $res")
                        serverEarlyError.set(res)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Server process ended", e)
                    serverEarlyError.set(e.message)
                }
            }

            // 5. Connect video (+ optional audio) + control sockets & read metadata header
            Thread.sleep(450)
            var connected = false
            for (retry in 1..25) {
                val earlyErr = serverEarlyError.get()
                if (earlyErr != null) {
                    return@withContext Pair(false, "Server exited: $earlyErr")
                }
                var s: Socket? = null
                var aus: Socket? = null
                var cs: Socket? = null
                try {
                    s = Socket("127.0.0.1", port)
                    s.tcpNoDelay = true
                    s.soTimeout = 3000

                    if (wantAudio) {
                        aus = Socket("127.0.0.1", port)
                        aus.tcpNoDelay = true
                    }

                    cs = Socket("127.0.0.1", port)
                    cs.tcpNoDelay = true

                    val dis = DataInputStream(s.getInputStream())
                    if (isUsingModern) {
                        val codecId = dis.readInt()
                        val flags = dis.readInt()
                        val vw = dis.readInt()
                        val vh = dis.readInt()
                        if (vw > 0 && vh > 0) {
                            targetWidth = vw
                            targetHeight = vh
                        }
                        Log.d(TAG, "v5.0.1 codecMeta (attempt $retry): codec=0x${Integer.toHexString(codecId)}, flags=0x${Integer.toHexString(flags)}, videoSize=${targetWidth}x${targetHeight}")
                    } else {
                        dis.readByte()
                        val nameBuf = ByteArray(64)
                        dis.readFully(nameBuf)
                        val vw = dis.readShort().toInt() and 0xFFFF
                        val vh = dis.readShort().toInt() and 0xFFFF
                        if (vw > 0 && vh > 0) {
                            targetWidth = vw
                            targetHeight = vh
                        }
                        Log.d(TAG, "v1.18 meta (attempt $retry): videoSize=${targetWidth}x${targetHeight}")
                    }

                    s.soTimeout = 0
                    videoSocket = s
                    audioSocket = aus
                    controlSocket = cs
                    connected = true
                    if (aus != null) {
                        startAudioPlayback(aus)
                    }
                    break
                } catch (e: Exception) {
                    try { s?.close() } catch (_: Exception) {}
                    try { aus?.close() } catch (_: Exception) {}
                    try { cs?.close() } catch (_: Exception) {}
                    Log.d(TAG, "Waiting for server stream (attempt $retry): ${e.message}")
                    Thread.sleep(250)
                }
            }

            if (!connected) {
                val extra = serverEarlyError.get()?.let { " ($it)" } ?: ""
                return@withContext Pair(false, "Could not connect to video stream on port $port$extra")
            }

            // 8. Launch target app inside virtual display if requested, or turn off main screen
            if (startAppPkg.isNotEmpty() && isUsingModern) {
                startApp(startAppPkg)
            } else if (!isVirtualDisplay && turnScreenOff) {
                setDisplayPower(false)
            }

            Pair(true, "OK")
        } catch (e: Exception) {
            Log.e(TAG, "Scrcpy mirror error", e)
            Pair(false, e.message ?: "Unknown error")
        }
    }

    data class TouchPoint(
        val action: Int,
        val pointerId: Long,
        val x: Int,
        val y: Int
    )

    /**
     * Sends a Scrcpy v5.0.1 INJECT_TOUCH_EVENT (32 bytes) on a background thread.
     * action: 0 = DOWN, 1 = UP, 2 = MOVE
     */
    fun sendTouchEvent(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        screenW: Int,
        screenH: Int
    ) {
        sendTouchBatch(listOf(TouchPoint(action, pointerId, x, y)), screenW, screenH)
    }

    /**
     * Sends a batch of INJECT_TOUCH_EVENT packets in a single socket write/flush
     * so multi-finger gestures (pinch-to-zoom) stay synchronized with zero jitter.
     */
    @Volatile private var pendingMoveBytes: ByteArray? = null
    @Volatile private var moveFlushScheduled = false

    fun sendTouchBatch(points: List<TouchPoint>, screenW: Int, screenH: Int) {
        val out = controlSocket?.getOutputStream() ?: return
        if (points.isEmpty() || screenW <= 0 || screenH <= 0) return

        val buf = ByteBuffer.allocate(32 * points.size).order(ByteOrder.BIG_ENDIAN)
        var isMoveOnly = true
        for (pt in points) {
            if (pt.action != 2) isMoveOnly = false
            val clampedX = pt.x.coerceIn(0, screenW - 1)
            val clampedY = pt.y.coerceIn(0, screenH - 1)
            val pressure: Short = if (pt.action == 1) 0 else 0xFFFF.toShort()
            buf.put(2.toByte()) // TYPE_INJECT_TOUCH_EVENT
            buf.put(pt.action.toByte())
            buf.putLong(pt.pointerId)
            buf.putInt(clampedX)
            buf.putInt(clampedY)
            buf.putShort(screenW.toShort())
            buf.putShort(screenH.toShort())
            buf.putShort(pressure)
            buf.putInt(0) // actionButton
            buf.putInt(0) // buttons
        }

        val bytes = buf.array()
        if (isMoveOnly) {
            pendingMoveBytes = bytes
            if (!moveFlushScheduled) {
                moveFlushScheduled = true
                controlExecutor.execute {
                    moveFlushScheduled = false
                    val moveBytes = pendingMoveBytes
                    pendingMoveBytes = null
                    if (moveBytes != null) {
                        try {
                            out.write(moveBytes)
                            out.flush()
                        } catch (e: Exception) {
                            Log.w(TAG, "Touch move write error: ${e.message}")
                            controlSocket = null
                        }
                    }
                }
            }
        } else {
            pendingMoveBytes = null
            controlExecutor.execute {
                try {
                    out.write(bytes)
                    out.flush()
                } catch (e: Exception) {
                    Log.w(TAG, "Touch write error: ${e.message}")
                    controlSocket = null
                }
            }
        }
    }

    /**
     * Sends Scrcpy's native SET_DISPLAY_POWER command (type=10) to turn the target
     * device's physical screen OFF/ON without putting Android to sleep.
     */
    fun setDisplayPower(powerOn: Boolean) {
        val out = controlSocket?.getOutputStream() ?: return
        val bytes = byteArrayOf(10.toByte(), if (powerOn) 1.toByte() else 0.toByte())
        controlExecutor.execute {
            try {
                out.write(bytes)
                out.flush()
                Log.d(TAG, "Sent SET_DISPLAY_POWER: powerOn=$powerOn")
            } catch (e: Exception) {
                Log.e(TAG, "setDisplayPower error", e)
            }
        }
    }

    /**
     * Sends Scrcpy's native TYPE_START_APP (type=16) to launch a package on the active display.
     */
    fun startApp(packageName: String) {
        val out = controlSocket?.getOutputStream() ?: return
        val pkgBytes = packageName.toByteArray(Charsets.UTF_8)
        if (pkgBytes.size > 255) return
        val buf = ByteBuffer.allocate(2 + pkgBytes.size).apply {
            put(16.toByte()) // TYPE_START_APP
            put(pkgBytes.size.toByte())
            put(pkgBytes)
        }.array()
        controlExecutor.execute {
            try {
                out.write(buf)
                out.flush()
                Log.d(TAG, "Sent TYPE_START_APP: $packageName")
            } catch (e: Exception) {
                Log.e(TAG, "startApp error", e)
            }
        }
    }

    /**
     * Sends Scrcpy's native TYPE_INJECT_KEYCODE (type=0) DOWN + UP to the mirrored display.
     */
    fun sendKeycode(keyCode: Int) {
        val out = controlSocket?.getOutputStream() ?: return
        val buf = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
            // ACTION_DOWN (0)
            put(0.toByte())
            put(0.toByte())
            putInt(keyCode)
            putInt(0)
            putInt(0)
            // ACTION_UP (1)
            put(0.toByte())
            put(1.toByte())
            putInt(keyCode)
            putInt(0)
            putInt(0)
        }.array()
        controlExecutor.execute {
            try {
                out.write(buf)
                out.flush()
            } catch (e: Exception) {
                Log.w(TAG, "sendKeycode error: ${e.message}")
                controlSocket = null
            }
        }
    }

    private fun startAudioPlayback(socket: Socket) {
        audioActive = true
        Thread {
            var track: AudioTrack? = null
            try {
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 32768))
                val codecId = dis.readInt()
                if (codecId == 0 || codecId == 1) {
                    Log.w(TAG, "Audio stream disabled or unsupported on target (codecId=$codecId)")
                    return@Thread
                }
                val sampleRate = 48000
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(8192)
                track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(minBuf * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2,
                        AudioTrack.MODE_STREAM
                    )
                }
                audioTrack = track
                track.play()

                var pcmBuf = ByteArray(16384)
                val flagConfig = 1L shl 63
                while (audioActive && !socket.isClosed) {
                    val ptsAndFlags = dis.readLong()
                    val packetSize = dis.readInt()
                    if (packetSize <= 0 || packetSize > 1024 * 1024) break
                    if (packetSize > pcmBuf.size) pcmBuf = ByteArray(packetSize)
                    dis.readFully(pcmBuf, 0, packetSize)
                    if ((ptsAndFlags and flagConfig) == 0L) {
                        track.write(pcmBuf, 0, packetSize)
                    }
                }
            } catch (e: Exception) {
                if (audioActive) Log.w(TAG, "Audio playback ended: ${e.message}")
            } finally {
                try { track?.stop(); track?.release() } catch (_: Exception) {}
                if (audioTrack === track) audioTrack = null
                try { socket.close() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; name = "ScrcpyAudio"; start() }
    }

    fun stopMirror(resetOverrides: Boolean = true) {
        audioActive = false
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
        try {
            videoSocket?.close()
            audioSocket?.close()
            controlSocket?.close()
        } catch (_: Exception) {}
        videoSocket = null
        audioSocket = null
        controlSocket = null

        val resetSize = didOverrideSize
        val resetDpi = didOverrideDpi
        val resetRot = didOverrideRotation
        val genAtStop = sessionGeneration
        didOverrideSize = false
        didOverrideDpi = false
        didOverrideRotation = false
        if (resetOverrides && (resetSize || resetDpi || resetRot)) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (sessionGeneration != genAtStop) return@launch
                    val resetCmds = mutableListOf<String>()
                    if (resetSize) resetCmds.add("wm size reset")
                    if (resetDpi) resetCmds.add("wm density reset")
                    if (resetRot) resetCmds.add("wm user-rotation free")
                    if (resetCmds.isNotEmpty()) {
                        AdbEngine.shell(resetCmds.joinToString("; "))
                        Log.d(TAG, "Reset target display overrides: ${resetCmds.joinToString("; ")}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed resetting display overrides", e)
                }
            }
        }
    }
}
