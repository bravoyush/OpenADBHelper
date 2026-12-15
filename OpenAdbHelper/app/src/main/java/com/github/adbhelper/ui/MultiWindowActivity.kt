package com.github.adbhelper.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.databinding.ActivityMultiWindowBinding
import com.github.adbhelper.databinding.ViewFloatingWindowBinding
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.AppMetaCache
import com.github.adbhelper.engine.PresetManager
import com.github.adbhelper.engine.ScrcpyEngine
import com.github.adbhelper.engine.ScrcpySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer

class MultiWindowActivity : AppCompatActivity() {

    private val TAG = "MultiWindowActivity"
    private lateinit var binding: ActivityMultiWindowBinding
    private val activeWindows = mutableListOf<FloatingWindowHolder>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMultiWindowBinding.inflate(layoutInflater)
        setContentView(binding.root)

        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val explicitTarget = intent.getStringExtra("TARGET")
        if (!explicitTarget.isNullOrEmpty()) {
            AdbEngine.currentTarget = explicitTarget
        } else if (AdbEngine.currentTarget.isEmpty()) {
            val lastIp = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE).getString("last_ip", "")
            if (!lastIp.isNullOrEmpty()) AdbEngine.currentTarget = lastIp
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                showExitAllDialog()
            }
        })

        binding.btnExitWorkspace.setOnClickListener { showExitAllDialog() }
        binding.btnAddWindow.setOnClickListener { showInWorkspaceAppPicker() }

        launchWindowFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchWindowFromIntent(intent)
    }

    private fun launchWindowFromIntent(intent: Intent?) {
        val pkg = intent?.getStringExtra("EXTRA_START_APP") ?: return
        val label = intent.getStringExtra("EXTRA_APP_LABEL") ?: pkg
        val newDisplay = intent.getStringExtra("EXTRA_NEW_DISPLAY") ?: ""
        val freeResize = intent.getBooleanExtra("EXTRA_FREE_RESIZE", false)
        val resStr = intent.getStringExtra("EXTRA_RESOLUTION") ?: "720p"
        val bitStr = intent.getStringExtra("EXTRA_BITRATE") ?: "8Mbps"

        val maxSize = when (resStr) {
            "720p" -> 720
            "1080p" -> 1080
            "Original" -> 0
            else -> 720
        }
        val bitRate = when (bitStr) {
            "4Mbps" -> 4_000_000
            "8Mbps" -> 8_000_000
            "16Mbps" -> 16_000_000
            else -> 8_000_000
        }

        addFloatingWindow(pkg, label, newDisplay, maxSize, bitRate, freeResize)
    }

    private fun addFloatingWindow(
        pkg: String,
        label: String,
        newDisplaySpec: String,
        maxSize: Int,
        bitRate: Int,
        flexMode: Boolean = false
    ) {
        val winBinding = ViewFloatingWindowBinding.inflate(layoutInflater, binding.workspaceRoot, false)
        val offset = (activeWindows.size % 5) * 48
        val lp = FrameLayout.LayoutParams(
            (360 * resources.displayMetrics.density).toInt(),
            (460 * resources.displayMetrics.density).toInt()
        ).apply {
            leftMargin = 32 + offset
            topMargin = 32 + offset
        }
        winBinding.root.layoutParams = lp
        winBinding.tvWindowTitle.text = label

        binding.workspaceRoot.addView(winBinding.root)
        binding.workspaceControls.bringToFront()

        val session = ScrcpySession(ScrcpySession.nextPort())
        val holder = FloatingWindowHolder(winBinding, session, isFlexEnabled = flexMode)
        activeWindows.add(holder)
        if (flexMode) {
            winBinding.btnToggleFlex.text = "FLEX"
            winBinding.btnToggleFlex.setTextColor(Color.parseColor("#4CAF50"))
            winBinding.btnToggleFlex.visibility = View.VISIBLE
        } else {
            winBinding.btnToggleFlex.visibility = View.GONE
        }

        // Bring to front on touch
        fun bringWindowToFront() {
            winBinding.root.bringToFront()
            binding.workspaceControls.bringToFront()
        }

        // Draggable title bar
        var dragDX = 0f
        var dragDY = 0f
        winBinding.windowTitleBar.setOnTouchListener { _, event ->
            bringWindowToFront()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragDX = winBinding.root.x - event.rawX
                    dragDY = winBinding.root.y - event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    winBinding.root.x = event.rawX + dragDX
                    winBinding.root.y = event.rawY + dragDY
                    true
                }
                else -> false
            }
        }

        // Flex mode is configured pre-launch (static indicator only)
        winBinding.btnToggleFlex.isClickable = false

        // Bottom-right resize grip
        var startRawX = 0f
        var startRawY = 0f
        var startW = 0
        var startH = 0
        val minSizePx = (180 * resources.displayMetrics.density).toInt()
        val titleBarHeightPx = (36 * resources.displayMetrics.density).toInt()

        winBinding.resizeGrip.setOnTouchListener { _, event ->
            bringWindowToFront()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startW = winBinding.root.width
                    startH = winBinding.root.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).toInt()
                    val dy = (event.rawY - startRawY).toInt()
                    val newW = (startW + dx).coerceAtLeast(minSizePx)
                    val newH = if (holder.isFlexEnabled) {
                        (startH + dy).coerceAtLeast(minSizePx)
                    } else {
                        val vw = session.videoWidth.coerceAtLeast(1)
                        val vh = session.videoHeight.coerceAtLeast(1)
                        val contentH = (newW.toFloat() * vh / vw).toInt()
                        (contentH + titleBarHeightPx).coerceAtLeast(minSizePx)
                    }
                    val curLp = winBinding.root.layoutParams
                    curLp.width = newW
                    curLp.height = newH
                    winBinding.root.layoutParams = curLp
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holder.isFlexEnabled) {
                        val contentW = winBinding.root.width
                        val contentH = (winBinding.root.height - titleBarHeightPx).coerceAtLeast(160)
                        session.resizeDisplay(contentW, contentH)
                    }
                    true
                }
                else -> false
            }
        }

        winBinding.btnWinBack.setOnClickListener {
            bringWindowToFront()
            session.sendKeycode(4)
        }

        winBinding.btnWinClose.setOnClickListener {
            closeWindow(holder)
        }

        // Multitouch forwarding inside TextureView
        winBinding.textureView.setOnTouchListener { view, event ->
            bringWindowToFront()
            val viewW = view.width
            val viewH = view.height
            val devW = session.videoWidth
            val devH = session.videoHeight
            if (viewW <= 0 || viewH <= 0 || devW <= 0 || devH <= 0) return@setOnTouchListener true

            fun mapX(rawX: Float) = (rawX * devW / viewW).toInt()
            fun mapY(rawY: Float) = (rawY * devH / viewH).toInt()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val idx = event.actionIndex
                    session.sendTouchBatch(
                        listOf(
                            ScrcpyEngine.TouchPoint(
                                action = 0,
                                pointerId = event.getPointerId(idx).toLong(),
                                x = mapX(event.getX(idx)),
                                y = mapY(event.getY(idx))
                            )
                        )
                    )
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
                    session.sendTouchBatch(batch)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    session.sendTouchBatch(
                        listOf(
                            ScrcpyEngine.TouchPoint(
                                action = 1,
                                pointerId = event.getPointerId(idx).toLong(),
                                x = mapX(event.getX(idx)),
                                y = mapY(event.getY(idx))
                            )
                        )
                    )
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
                    session.sendTouchBatch(batch)
                }
            }
            true
        }

        // Start session when TextureView surface is ready
        winBinding.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                val surface = Surface(st)
                holder.surface = surface
                lifecycleScope.launch {
                    val (ok, err) = session.startVirtualApp(newDisplaySpec, pkg, maxSize, bitRate, flexDisplay = false)
                    if (ok && !holder.isClosed) {
                        winBinding.pbWinLoading.visibility = View.GONE
                        if (!holder.isFlexEnabled) {
                            applyAspectToWindow(holder)
                        }
                        startWindowDecoding(holder, surface)
                    } else if (!holder.isClosed) {
                        Toast.makeText(this@MultiWindowActivity, "Failed to start $label: $err", Toast.LENGTH_SHORT).show()
                        closeWindow(holder)
                    }
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                closeWindow(holder)
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun applyAspectToWindow(holder: FloatingWindowHolder) {
        val vw = holder.session.videoWidth.coerceAtLeast(1)
        val vh = holder.session.videoHeight.coerceAtLeast(1)
        val titleBarPx = (36 * resources.displayMetrics.density).toInt()
        val rootLp = holder.binding.root.layoutParams
        val curW = if (rootLp.width > 0) rootLp.width else (360 * resources.displayMetrics.density).toInt()
        val desiredH = (curW.toFloat() * vh / vw).toInt() + titleBarPx
        val maxH = (binding.workspaceRoot.height * 0.85f).toInt().coerceAtLeast(desiredH)
        if (desiredH <= maxH) {
            rootLp.height = desiredH
        } else {
            rootLp.height = maxH
            rootLp.width = ((maxH - titleBarPx).toFloat() * vw / vh).toInt()
        }
        holder.binding.root.layoutParams = rootLp
    }

    private fun startWindowDecoding(holder: FloatingWindowHolder, surface: Surface) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val socket = holder.session.videoSocket ?: return@launch
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
                var vw = holder.session.videoWidth
                var vh = holder.session.videoHeight

                var codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh), surface, null, 0)
                codec.start()
                holder.codec = codec

                var frameBuf = ByteArray(256 * 1024)
                val info = MediaCodec.BufferInfo()
                val flagConfig = 1L shl 63
                val flagKeyFrame = 1L shl 62
                var framePtsUs = 0L

                while (holder.session.isActive && !holder.isClosed) {
                    val ptsAndFlags = dis.readLong()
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

                    val targetW = holder.session.videoWidth
                    val targetH = holder.session.videoHeight
                    if (isConfig && (targetW != vw || targetH != vh)) {
                        val activeSurface = holder.surface ?: surface
                        try {
                            codec.stop()
                            codec.release()
                        } catch (_: Exception) {}
                        vw = targetW
                        vh = targetH
                        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        codec.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh), activeSurface, null, 0)
                        codec.start()
                        holder.codec = codec
                    }

                    var queued = false
                    while (!queued && holder.session.isActive && !holder.isClosed) {
                        drainCodecOutput(codec, info)
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf: ByteBuffer? = codec.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(frameBuf, 0, packetSize)
                            codec.queueInputBuffer(inIdx, 0, packetSize, pts, codecFlags)
                            queued = true
                        }
                    }
                    drainCodecOutput(codec, info)
                }
            } catch (e: Exception) {
                if (!holder.isClosed) {
                    Log.e(TAG, "Decode error in window", e)
                }
            }
        }
    }

    private fun drainCodecOutput(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        var outIdx = codec.dequeueOutputBuffer(info, 0)
        while (outIdx >= 0) {
            codec.releaseOutputBuffer(outIdx, true)
            outIdx = codec.dequeueOutputBuffer(info, 0)
        }
    }

    private fun closeWindow(holder: FloatingWindowHolder) {
        if (holder.isClosed) return
        holder.isClosed = true
        holder.session.stop()
        try {
            holder.codec?.stop()
            holder.codec?.release()
        } catch (_: Exception) {}
        try {
            holder.surface?.release()
        } catch (_: Exception) {}
        holder.codec = null
        holder.surface = null
        activeWindows.remove(holder)
        runOnUiThread {
            binding.workspaceRoot.removeView(holder.binding.root)
            if (activeWindows.isEmpty() && !isFinishing) {
                finish()
            }
        }
    }

    private fun showInWorkspaceAppPicker() {
        lifecycleScope.launch {
            val out = AdbEngine.shell("pm list packages -3")
            val labels = AppMetaCache.fetchLabels()
            val pkgs = withContext(Dispatchers.Default) {
                out.lines()
                    .mapNotNull { line ->
                        val p = line.removePrefix("package:").trim()
                        if (p.isNotEmpty()) Pair(p, labels[p] ?: p) else null
                    }
                    .sortedBy { it.second.lowercase() }
            }
            if (pkgs.isEmpty()) return@launch
            val displayNames = pkgs.map { it.second }.toTypedArray()
            AlertDialog.Builder(this@MultiWindowActivity)
                .setTitle("Add Floating App")
                .setItems(displayNames) { _, which ->
                    val (pkg, label) = pkgs[which]
                    val presets = PresetManager.getAllPresets(this@MultiWindowActivity)
                    val presetNames = presets.map { it.name }.toTypedArray()
                    AlertDialog.Builder(this@MultiWindowActivity)
                        .setTitle("Preset for '$label'")
                        .setItems(presetNames) { _, pIdx ->
                            val preset = presets[pIdx]
                            val (tabSize, tabDpi) = PresetManager.getTabletMetrics(this@MultiWindowActivity)
                            val rSize = if (preset.targetWmSize == "Match Tablet") tabSize else preset.targetWmSize
                            val rDpi = if (preset.targetWmDpi == "Match Tablet") tabDpi else preset.targetWmDpi
                            val spec = when {
                                rSize != "Original" && rDpi != "Original" -> "$rSize/$rDpi"
                                rSize != "Original" -> rSize
                                rDpi != "Original" -> "/$rDpi"
                                else -> "auto"
                            }
                            addFloatingWindow(pkg, label, spec, 720, 4_000_000)
                        }
                        .show()
                }
                .show()
        }
    }

    private fun showExitAllDialog() {
        AlertDialog.Builder(this)
            .setTitle("Exit Multi-Window Workspace")
            .setMessage("Are you sure you want to close all floating app windows?")
            .setPositiveButton("Exit All") { _, _ ->
                activeWindows.toList().forEach { closeWindow(it) }
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeWindows.toList().forEach {
            it.isClosed = true
            it.session.stop()
            try {
                it.codec?.stop()
                it.codec?.release()
            } catch (_: Exception) {}
        }
        activeWindows.clear()
    }

    data class FloatingWindowHolder(
        val binding: ViewFloatingWindowBinding,
        val session: ScrcpySession,
        var codec: MediaCodec? = null,
        var surface: Surface? = null,
        var isFlexEnabled: Boolean = false,
        @Volatile var isClosed: Boolean = false
    )
}
