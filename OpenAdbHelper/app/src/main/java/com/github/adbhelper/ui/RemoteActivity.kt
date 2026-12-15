package com.github.adbhelper.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.databinding.ActivityRemoteBinding
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.ScrcpyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.InputStream
import java.nio.ByteBuffer

class RemoteActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private val TAG = "RemoteActivity"
    private lateinit var binding: ActivityRemoteBinding
    private var mediaCodec: MediaCodec? = null
    private var isStreaming = false
    private var isTargetScreenOff = false
    private var isAutoRotatePhone = false
    private var lastSyncedLandscape: Boolean? = null
    private var mirrorJob: kotlinx.coroutines.Job? = null
    private var decodeJob: kotlinx.coroutines.Job? = null
    private var streamStartTimeMs = 0L
    private var retriedWithoutAudio = false
    private var showStats = false
    private var statFrameCount = 0
    private var statLastTsNs = 0L

    // Drag variables for floating navbar
    private var dX = 0f
    private var dY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val explicitTarget = intent.getStringExtra("TARGET")
        if (!explicitTarget.isNullOrEmpty()) {
            AdbEngine.currentTarget = explicitTarget
        } else if (AdbEngine.currentTarget.isEmpty()) {
            val lastIp = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE).getString("last_ip", "")
            if (!lastIp.isNullOrEmpty()) AdbEngine.currentTarget = lastIp
        }

        isTargetScreenOff = intent.getBooleanExtra("EXTRA_SCREEN_OFF", false)
        val isFullscreen = intent.getBooleanExtra("EXTRA_FULLSCREEN", true)
        val navbarPos = intent.getStringExtra("EXTRA_NAVBAR") ?: "Floating"
        val orientationPref = intent.getStringExtra("EXTRA_ORIENTATION")
            ?: getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE).getString("remote_orientation", "Auto Rotate")
        applyOrientationPref(orientationPref)

        binding.remoteRoot.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                updateSurfaceAspect()
            }
        }

        if (isFullscreen) {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val ignoreNotch = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
                    .getBoolean("remote_ignore_notch", false)
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, !ignoreNotch)
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = if (ignoreNotch) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
                }
                window.attributes = lp
            }
            hideSystemUi()
        }

        // Handle hardware/gesture back button with confirmation dialog
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                showExitConfirmDialog()
            }
        })

        // Essential: place SurfaceView on top of the black background window to avoid blank black screen
        binding.surfaceView.setZOrderMediaOverlay(true)
        binding.surfaceView.holder.setFormat(PixelFormat.TRANSLUCENT)
        binding.surfaceView.holder.addCallback(this)

        setupNavbar(navbarPos)
        binding.floatingNavBar.bringToFront()
        showStats = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
            .getBoolean("remote_show_stats", false)
        binding.tvStreamStats.visibility = if (showStats) View.VISIBLE else View.GONE
        binding.tvStreamStats.bringToFront()
        binding.bottomNavBar.bringToFront()

        // Full multitouch forwarding mapped from remoteRoot through surfaceView bounds to target device
        binding.remoteRoot.setOnTouchListener { _, event ->
            val sv = binding.surfaceView
            val viewW = sv.width
            val viewH = sv.height
            val devW = ScrcpyEngine.targetWidth
            val devH = ScrcpyEngine.targetHeight
            if (viewW <= 0 || viewH <= 0 || devW <= 0 || devH <= 0) return@setOnTouchListener true

            val offsetX = sv.left.toFloat()
            val offsetY = sv.top.toFloat()

            fun mapX(rawX: Float): Int = ((rawX - offsetX) * devW / viewW).toInt()
            fun mapY(rawY: Float): Int = ((rawY - offsetY) * devH / viewH).toInt()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val idx = event.actionIndex
                    val pointerId = event.getPointerId(idx).toLong()
                    ScrcpyEngine.sendTouchEvent(0, pointerId, mapX(event.getX(idx)), mapY(event.getY(idx)), devW, devH)
                }
                MotionEvent.ACTION_MOVE -> {
                    val batch = ArrayList<ScrcpyEngine.TouchPoint>(event.pointerCount)
                    for (i in 0 until event.pointerCount) {
                        batch.add(
                            ScrcpyEngine.TouchPoint(
                                action = 2,
                                pointerId = event.getPointerId(i).toLong(),
                                x = mapX(event.getX(i)),
                                y = mapY(event.getY(i))
                            )
                        )
                    }
                    ScrcpyEngine.sendTouchBatch(batch, devW, devH)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    val pointerId = event.getPointerId(idx).toLong()
                    ScrcpyEngine.sendTouchEvent(1, pointerId, mapX(event.getX(idx)), mapY(event.getY(idx)), devW, devH)
                }
                MotionEvent.ACTION_CANCEL -> {
                    val batch = ArrayList<ScrcpyEngine.TouchPoint>(event.pointerCount)
                    for (i in 0 until event.pointerCount) {
                        batch.add(
                            ScrcpyEngine.TouchPoint(
                                action = 1,
                                pointerId = event.getPointerId(i).toLong(),
                                x = mapX(event.getX(i)),
                                y = mapY(event.getY(i))
                            )
                        )
                    }
                    ScrcpyEngine.sendTouchBatch(batch, devW, devH)
                }
            }
            true
        }
    }

    override fun onNewIntent(newIntent: android.content.Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        val orientationPref = newIntent.getStringExtra("EXTRA_ORIENTATION")
            ?: getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE).getString("remote_orientation", "Auto Rotate")
        applyOrientationPref(orientationPref)
    }

    private fun applyOrientationPref(orientationPref: String?) {
        isAutoRotatePhone = (orientationPref == null || orientationPref == "Auto Rotate")
        requestedOrientation = when (orientationPref) {
            "Lock Landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "Lock Portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "Follow Host (No Force)" -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSurfaceAspect()
        if (isStreaming && isAutoRotatePhone && (intent.getStringExtra("EXTRA_NEW_DISPLAY") ?: "").isEmpty()) {
            val isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (lastSyncedLandscape != isLandscape) {
                lastSyncedLandscape = isLandscape
                reconnectForRotation()
            }
        }
    }

    private fun reconnectForRotation() {
        isStreaming = false
        decodeJob?.cancel()
        mirrorJob?.cancel()
        binding.pbLoading.visibility = View.VISIBLE
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null
        ScrcpyEngine.stopMirror(resetOverrides = false)
        startMirrorSession(binding.surfaceView.holder)
    }

    private fun updateSurfaceAspect() {
        val width = ScrcpyEngine.targetWidth
        val height = ScrcpyEngine.targetHeight
        val keepAspect = intent.getStringExtra("EXTRA_ASPECT") ?: "Keep Original"
        if (keepAspect.contains("Stretch", ignoreCase = true)) {
            val lp = binding.surfaceView.layoutParams as FrameLayout.LayoutParams
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT
            binding.surfaceView.layoutParams = lp
            return
        }
        val rootW = binding.remoteRoot.width
        val rootH = binding.remoteRoot.height
        if (rootW > 0 && rootH > 0 && width > 0 && height > 0) {
            val scale = minOf(rootW.toFloat() / width.toFloat(), rootH.toFloat() / height.toFloat())
            val targetW = (width * scale).toInt()
            val targetH = (height * scale).toInt()
            val lp = binding.surfaceView.layoutParams as FrameLayout.LayoutParams
            if (lp.width != targetW || lp.height != targetH) {
                lp.width = targetW
                lp.height = targetH
                lp.gravity = Gravity.CENTER
                binding.surfaceView.layoutParams = lp
            }
        }
    }

    private fun showExitConfirmDialog() {
        AlertDialog.Builder(this)
            .setTitle("Exit Remote Control")
            .setMessage("Are you sure you want to exit remote control?")
            .setPositiveButton("Exit") { _, _ ->
                // Restore target screen if we turned it off before exiting
                if (isTargetScreenOff) {
                    ScrcpyEngine.setDisplayPower(true)
                }
                isStreaming = false
                ScrcpyEngine.stopMirror()
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.hide(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }

    private fun setupNavbar(position: String) {
        when (position) {
            "Bottom" -> {
                binding.floatingNavBar.visibility = View.GONE
                binding.bottomNavBar.visibility = View.VISIBLE
            }
            "Do Not Show" -> {
                binding.floatingNavBar.visibility = View.GONE
                binding.bottomNavBar.visibility = View.GONE
            }
            else -> { // "Floating"
                binding.floatingNavBar.visibility = View.VISIBLE
                binding.bottomNavBar.visibility = View.GONE

                var isCollapsed = false
                var startRawX = 0f
                var startRawY = 0f
                var moved = false

                fun moveBar(rawX: Float, rawY: Float) {
                    val maxX = (binding.remoteRoot.width - binding.floatingNavBar.width).coerceAtLeast(0).toFloat()
                    val maxY = (binding.remoteRoot.height - binding.floatingNavBar.height).coerceAtLeast(0).toFloat()
                    binding.floatingNavBar.x = (rawX + dX).coerceIn(0f, maxX)
                    binding.floatingNavBar.y = (rawY + dY).coerceIn(0f, maxY)
                }

                binding.ivDragHandle.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            dX = binding.floatingNavBar.x - event.rawX
                            dY = binding.floatingNavBar.y - event.rawY
                            startRawX = event.rawX
                            startRawY = event.rawY
                            moved = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (kotlin.math.abs(event.rawX - startRawX) > 10f ||
                                kotlin.math.abs(event.rawY - startRawY) > 10f
                            ) {
                                moved = true
                            }
                            if (moved) moveBar(event.rawX, event.rawY)
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!moved) {
                                isCollapsed = !isCollapsed
                                val vis = if (isCollapsed) View.GONE else View.VISIBLE
                                binding.btnNavPopOverlay.visibility = vis
                                binding.btnNavPower.visibility = vis
                                binding.btnNavRecents.visibility = vis
                                binding.btnNavHome.visibility = vis
                                binding.btnNavBack.visibility = vis
                                binding.btnNavClose.visibility = vis
                            }
                            true
                        }
                        else -> false
                    }
                }

                // Allow dragging from anywhere on the floating bar if finger drags > 12px
                binding.floatingNavBar.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            dX = binding.floatingNavBar.x - event.rawX
                            dY = binding.floatingNavBar.y - event.rawY
                            startRawX = event.rawX
                            startRawY = event.rawY
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (kotlin.math.abs(event.rawX - startRawX) > 12f ||
                                kotlin.math.abs(event.rawY - startRawY) > 12f
                            ) {
                                moveBar(event.rawX, event.rawY)
                            }
                            true
                        }
                        else -> true
                    }
                }
            }
        }

        updatePowerTint()

        // Floating Navbar button listeners
        binding.btnNavPopOverlay.setOnClickListener { launchPhoneDisplayOverlay() }
        binding.btnNavAppGrid.setOnClickListener { launchAppGridOverlay() }
        binding.btnNavBack.setOnClickListener { sendKeyEvent(4) }
        binding.btnNavHome.setOnClickListener { sendKeyEvent(3) }
        binding.btnNavRecents.setOnClickListener { sendKeyEvent(187) }
        binding.btnNavPower.setOnClickListener { toggleTargetScreenPower() }
        binding.btnNavClose.setOnClickListener { showExitConfirmDialog() }

        // Bottom Navbar button listeners
        binding.btnBottomBack.setOnClickListener { sendKeyEvent(4) }
        binding.btnBottomHome.setOnClickListener { sendKeyEvent(3) }
        binding.btnBottomRecents.setOnClickListener { sendKeyEvent(187) }
        binding.btnBottomPower.setOnClickListener { toggleTargetScreenPower() }
        binding.btnBottomClose.setOnClickListener { showExitConfirmDialog() }
    }

    private fun launchPhoneDisplayOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !android.provider.Settings.canDrawOverlays(this)
        ) {
            Toast.makeText(this, "Grant 'Display over other apps' permission", Toast.LENGTH_LONG).show()
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            return
        }
        val svcIntent = android.content.Intent(this, com.github.adbhelper.engine.OverlayStreamService::class.java).apply {
            putExtra("TARGET", AdbEngine.currentTarget)
            putExtra("EXTRA_NEW_DISPLAY", "")
            putExtra("EXTRA_START_APP", "")
            putExtra("EXTRA_APP_LABEL", "Phone Screen")
            putExtra("EXTRA_FREE_RESIZE", false)
            putExtra("EXTRA_RESOLUTION", "720p")
            putExtra("EXTRA_BITRATE", "8Mbps")
        }
        androidx.core.content.ContextCompat.startForegroundService(this, svcIntent)
    }

    private fun launchAppGridOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !android.provider.Settings.canDrawOverlays(this)
        ) {
            Toast.makeText(this, "Grant 'Display over other apps' permission", Toast.LENGTH_LONG).show()
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            return
        }
        val svcIntent = android.content.Intent(this, com.github.adbhelper.engine.OverlayStreamService::class.java).apply {
            putExtra("TARGET", AdbEngine.currentTarget)
            putExtra("EXTRA_OPEN_APP_GRID", true)
        }
        androidx.core.content.ContextCompat.startForegroundService(this, svcIntent)
    }

    private fun toggleTargetScreenPower() {
        isTargetScreenOff = !isTargetScreenOff
        ScrcpyEngine.setDisplayPower(!isTargetScreenOff)
        updatePowerTint()
        val msg = if (isTargetScreenOff) "Phone screen turned OFF (mirroring active)" else "Phone screen turned ON"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun updatePowerTint() {
        val color = if (isTargetScreenOff) Color.parseColor("#4CAF50") else Color.WHITE
        binding.btnNavPower.setColorFilter(color)
        binding.btnBottomPower.setColorFilter(color)
    }

    private fun sendKeyEvent(keyCode: Int) {
        if (ScrcpyEngine.controlSocket != null) {
            ScrcpyEngine.sendKeycode(keyCode)
        } else {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    AdbEngine.adbTarget("shell", "input", "keyevent", keyCode.toString())
                } catch (e: Exception) {
                    Log.e(TAG, "Failed sending keyevent $keyCode", e)
                }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (AdbEngine.currentTarget.isEmpty()) {
            val prefs = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
            AdbEngine.currentTarget = prefs.getString("last_ip", "192.168.1.4:5555") ?: "192.168.1.4:5555"
        }
        startMirrorSession(holder)
    }

    private fun startMirrorSession(holder: SurfaceHolder, forceNoAudio: Boolean = false) {

        val resStr = intent.getStringExtra("EXTRA_RESOLUTION") ?: "Auto Adjust"
        val targetWmSize = intent.getStringExtra("EXTRA_TARGET_WM_SIZE") ?: "Original"
        val targetWmDpi = intent.getStringExtra("EXTRA_TARGET_WM_DPI") ?: "Original"
        val newDisplaySpec = intent.getStringExtra("EXTRA_NEW_DISPLAY") ?: ""
        val startAppPkg = intent.getStringExtra("EXTRA_START_APP") ?: ""
        val bitrateStr = intent.getStringExtra("EXTRA_BITRATE") ?: "12Mbps"
        val turnScreenOff = intent.getBooleanExtra("EXTRA_SCREEN_OFF", false)
        val compatMode = intent.getBooleanExtra("EXTRA_COMPAT_MODE", false)
        val orientationPref = intent.getStringExtra("EXTRA_ORIENTATION")
            ?: getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE).getString("remote_orientation", "Auto Rotate")
            ?: "Auto Rotate"

        val maxSize = when (resStr) {
            "720p" -> 720
            "1080p" -> 1080
            "Original" -> 0
            else -> 1024
        }

        val bitRate = when (bitrateStr) {
            "4Mbps" -> 4_000_000
            "8Mbps" -> 8_000_000
            "16Mbps" -> 16_000_000
            else -> 12_000_000
        }

        mirrorJob?.cancel()
        mirrorJob = lifecycleScope.launch {
            var effectiveWmSize = targetWmSize
            if (isAutoRotatePhone && newDisplaySpec.isEmpty()) {
                val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                lastSyncedLandscape = isLandscape
                ScrcpyEngine.syncTargetOrientationToTablet(isLandscape, targetWmSize)
                // Prevent startMirror from overwriting the oriented wm size we just applied
                val parts = targetWmSize.lowercase().split("x")
                val rw = parts.getOrNull(0)?.trim()?.toIntOrNull()
                val rh = parts.getOrNull(1)?.trim()?.toIntOrNull()
                if (rw != null && rh != null && targetWmSize != "Original") {
                    val big = maxOf(rw, rh)
                    val small = minOf(rw, rh)
                    effectiveWmSize = "${small}x${big}"
                }
            }

            val (started, errorMsg) = ScrcpyEngine.startMirror(
                maxSize = maxSize,
                bitRate = bitRate,
                turnScreenOff = turnScreenOff,
                forceCompatMode = compatMode,
                targetWmSize = effectiveWmSize,
                targetWmDpi = targetWmDpi,
                newDisplaySpec = newDisplaySpec,
                startAppPkg = startAppPkg,
                orientationPref = orientationPref,
                forceNoAudio = forceNoAudio
            )

            if (started) {
                binding.pbLoading.visibility = View.GONE
                startDecoding(holder)
            } else {
                Toast.makeText(this@RemoteActivity, "Mirroring error: $errorMsg", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun startDecoding(holder: SurfaceHolder) {
        isStreaming = true
        streamStartTimeMs = System.currentTimeMillis()
        decodeJob?.cancel()
        decodeJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val socket = ScrcpyEngine.videoSocket ?: return@launch
                val input: InputStream = socket.getInputStream()

                var width = ScrcpyEngine.targetWidth
                var height = ScrcpyEngine.targetHeight

                runOnUiThread { updateSurfaceAspect() }

                // Setup H.264 video decoder with Surface
                val lowLatency = ScrcpyEngine.isLowLatencyMode()
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        setInteger(MediaFormat.KEY_MAX_WIDTH, 1920)
                        setInteger(MediaFormat.KEY_MAX_HEIGHT, 1920)
                    }
                    if (lowLatency) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        }
                    }
                }
                val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(format, holder.surface, null, 0)
                codec.start()
                mediaCodec = codec

                val outputThread = Thread {
                    val outInfo = MediaCodec.BufferInfo()
                    while (isStreaming && mediaCodec === codec) {
                        try {
                            val outIndex = codec.dequeueOutputBuffer(outInfo, 10_000)
                            if (outIndex >= 0) {
                                codec.releaseOutputBuffer(outIndex, true)
                                if (showStats) {
                                    statFrameCount++
                                    val now = System.nanoTime()
                                    if (statLastTsNs == 0L) {
                                        statLastTsNs = now
                                    } else {
                                        val elapsedNs = now - statLastTsNs
                                        if (elapsedNs >= 1_000_000_000L) {
                                            val fps = (statFrameCount * 1_000_000_000.0 / elapsedNs).toInt()
                                            val text = "$fps fps • ${ScrcpyEngine.targetWidth}×${ScrcpyEngine.targetHeight}"
                                            statFrameCount = 0
                                            statLastTsNs = now
                                            runOnUiThread { binding.tvStreamStats.text = text }
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            if (!isStreaming) break
                        }
                    }
                }.apply { isDaemon = true; name = "RemoteVideoOut"; start() }

                val dis = java.io.DataInputStream(java.io.BufferedInputStream(input, 8192))
                var frameBuf = ByteArray(256 * 1024)
                val info = MediaCodec.BufferInfo()

                val flagConfig = 1L shl 63
                val flagKeyFrame = 1L shl 62
                var framePtsUs = 0L

                while (isStreaming) {
                    val ptsAndFlags = dis.readLong()
                    val upper32 = (ptsAndFlags ushr 32).toInt()
                    if (upper32 == 0x80000000.toInt() || upper32 == 0x80000001.toInt()) {
                        // Phone rotated: scrcpy v5 sends 12-byte SessionMeta (flags + newW + newH)
                        val newW = (ptsAndFlags and 0xFFFFFFFFL).toInt()
                        val newH = dis.readInt()
                        if (newW > 0 && newH > 0) {
                            width = newW
                            height = newH
                            ScrcpyEngine.targetWidth = newW
                            ScrcpyEngine.targetHeight = newH
                            try { codec.flush() } catch (_: Exception) {}
                            runOnUiThread { updateSurfaceAspect() }
                            Log.d(TAG, "Adapted RemoteActivity to rotation SessionMeta: ${width}x${height}")
                        }
                        continue
                    }

                    val packetSize = dis.readInt()
                    if (packetSize <= 0 || packetSize > 16 * 1024 * 1024) break

                    if (packetSize > frameBuf.size) {
                        frameBuf = ByteArray(packetSize)
                    }
                    dis.readFully(frameBuf, 0, packetSize)

                    val isConfig = (ptsAndFlags and flagConfig) != 0L
                    val isKeyFrame = (ptsAndFlags and flagKeyFrame) != 0L
                    val pts = if (isConfig) 0L else {
                        val p = framePtsUs
                        framePtsUs += 16_666L
                        p
                    }
                    var codecFlags = 0
                    if (isConfig) codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    if (isKeyFrame) codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME

                    var queued = false
                    while (!queued && isStreaming) {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val inputBuffer: ByteBuffer? = codec.getInputBuffer(inIndex)
                            inputBuffer?.clear()
                            inputBuffer?.put(frameBuf, 0, packetSize)
                            codec.queueInputBuffer(inIndex, 0, packetSize, pts, codecFlags)
                            queued = true
                        }
                    }
                }
                outputThread.interrupt()
            } catch (e: Exception) {
                Log.e(TAG, "Video decode error", e)
                val quickEof = e is java.io.EOFException &&
                    !retriedWithoutAudio &&
                    ScrcpyEngine.lastUsedAudio &&
                    (System.currentTimeMillis() - streamStartTimeMs) < 4000L
                if (quickEof && isStreaming && !isFinishing && !isDestroyed) {
                    retriedWithoutAudio = true
                    runOnUiThread {
                        Toast.makeText(this@RemoteActivity, "Target blocked audio capture; retrying video-only...", Toast.LENGTH_SHORT).show()
                        isStreaming = false
                        binding.pbLoading.visibility = View.VISIBLE
                        try {
                            mediaCodec?.stop()
                            mediaCodec?.release()
                        } catch (_: Exception) {}
                        mediaCodec = null
                        ScrcpyEngine.stopMirror(resetOverrides = false)
                        startMirrorSession(holder, forceNoAudio = true)
                    }
                } else if (isStreaming && !isFinishing && !isDestroyed) {
                    runOnUiThread {
                        Toast.makeText(this@RemoteActivity, "Stream disconnected (${e.javaClass.simpleName})", Toast.LENGTH_SHORT).show()
                        isStreaming = false
                        ScrcpyEngine.stopMirror()
                        finish()
                    }
                }
            }
        }
    }

    private fun drainOutput(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        try {
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(info, 0)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // Do NOT overwrite ScrcpyEngine.targetWidth/targetHeight with macroblock-padded decoder dimensions
                    // (e.g. 308x720 padded to 320x720), or scrcpy-server will ignore touches!
                } else if (outIndex >= 0) {
                    codec.releaseOutputBuffer(outIndex, true)
                    if (showStats) {
                        statFrameCount++
                        val now = System.nanoTime()
                        if (statLastTsNs == 0L) {
                            statLastTsNs = now
                        } else {
                            val elapsedNs = now - statLastTsNs
                            if (elapsedNs >= 1_000_000_000L) {
                                val fps = (statFrameCount * 1_000_000_000.0 / elapsedNs).toInt()
                                val text = "$fps fps • ${ScrcpyEngine.targetWidth}×${ScrcpyEngine.targetHeight}"
                                statFrameCount = 0
                                statLastTsNs = now
                                runOnUiThread { binding.tvStreamStats.text = text }
                            }
                        }
                    }
                } else {
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "drainOutput exception", e)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isStreaming = false
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null
        ScrcpyEngine.stopMirror()
    }

    override fun onDestroy() {
        super.onDestroy()
        isStreaming = false
        ScrcpyEngine.stopMirror()
    }
}
