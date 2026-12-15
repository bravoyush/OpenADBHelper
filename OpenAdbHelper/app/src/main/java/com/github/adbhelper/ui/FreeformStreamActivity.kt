package com.github.adbhelper.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.R
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.ScrcpyEngine
import com.github.adbhelper.engine.ScrcpySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer

/**
 * Independent OS-managed Task / Freeform window for a single streamed phone app.
 * Automatically forwards OS window resizes to Scrcpy's Virtual Display via TYPE_RESIZE_DISPLAY.
 */
class FreeformStreamActivity : AppCompatActivity() {

    private val TAG = "FreeformStreamActivity"
    private lateinit var rootLayout: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnFlex: TextView
    private var session: ScrcpySession? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var isFlexEnabled = false
    private var sessionStarted = false
    private var decodedWidth = 0
    private var decodedHeight = 0
    private var resizeDebounceJob: Job? = null
    @Volatile private var isClosed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val explicitTarget = intent.getStringExtra("TARGET")
        if (!explicitTarget.isNullOrEmpty()) {
            AdbEngine.currentTarget = explicitTarget
        } else if (AdbEngine.currentTarget.isEmpty()) {
            val lastIp = getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE).getString("last_ip", "")
            if (!lastIp.isNullOrEmpty()) AdbEngine.currentTarget = lastIp
        }

        val appLabel = intent.getStringExtra("EXTRA_APP_LABEL") ?: "Virtual App"
        val startAppPkg = intent.getStringExtra("EXTRA_START_APP") ?: ""
        val newDisplaySpec = intent.getStringExtra("EXTRA_NEW_DISPLAY") ?: ""
        isFlexEnabled = intent.getBooleanExtra("EXTRA_FREE_RESIZE", false)
        val resStr = intent.getStringExtra("EXTRA_RESOLUTION") ?: "720p"
        val bitStr = intent.getStringExtra("EXTRA_BITRATE") ?: "8Mbps"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setTaskDescription(ActivityManager.TaskDescription.Builder().setLabel(appLabel).build())
        } else {
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(appLabel))
        }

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

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val root = rootLayout

        textureView = TextureView(this)
        root.addView(
            textureView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )

        progressBar = ProgressBar(this)
        root.addView(
            progressBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Compact floating mini-controls in top-right corner
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_floating_bar)
            setPadding(16, 8, 16, 8)
            elevation = 12f
        }

        btnFlex = TextView(this).apply {
            visibility = View.GONE
        }

        val btnPopOverlay = ImageView(this).apply {
            setImageResource(R.drawable.ic_phone_stream)
            setColorFilter(Color.parseColor("#4FC3F7"))
            setPadding(12, 8, 12, 8)
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    !android.provider.Settings.canDrawOverlays(this@FreeformStreamActivity)
                ) {
                    Toast.makeText(this@FreeformStreamActivity, "Grant 'Display over other apps' permission", Toast.LENGTH_LONG).show()
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                    return@setOnClickListener
                }
                val svcIntent = android.content.Intent(this@FreeformStreamActivity, com.github.adbhelper.engine.OverlayStreamService::class.java).apply {
                    putExtra("TARGET", AdbEngine.currentTarget)
                    putExtra("EXTRA_NEW_DISPLAY", "")
                    putExtra("EXTRA_START_APP", "")
                    putExtra("EXTRA_APP_LABEL", "Phone Screen")
                    putExtra("EXTRA_FREE_RESIZE", false)
                    putExtra("EXTRA_RESOLUTION", "720p")
                    putExtra("EXTRA_BITRATE", "8Mbps")
                }
                androidx.core.content.ContextCompat.startForegroundService(this@FreeformStreamActivity, svcIntent)
            }
        }

        val btnAppGrid = ImageView(this).apply {
            setImageResource(R.drawable.ic_apps_grid)
            setColorFilter(Color.parseColor("#81C784"))
            setPadding(12, 8, 12, 8)
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    !android.provider.Settings.canDrawOverlays(this@FreeformStreamActivity)
                ) {
                    Toast.makeText(this@FreeformStreamActivity, "Grant 'Display over other apps' permission", Toast.LENGTH_LONG).show()
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                    return@setOnClickListener
                }
                val svcIntent = android.content.Intent(this@FreeformStreamActivity, com.github.adbhelper.engine.OverlayStreamService::class.java).apply {
                    putExtra("TARGET", AdbEngine.currentTarget)
                    putExtra("EXTRA_OPEN_APP_GRID", true)
                }
                androidx.core.content.ContextCompat.startForegroundService(this@FreeformStreamActivity, svcIntent)
            }
        }

        val btnBack = ImageView(this).apply {
            setImageResource(R.drawable.ic_remote_back)
            setColorFilter(Color.WHITE)
            setPadding(12, 8, 12, 8)
            setOnClickListener { session?.sendKeycode(4) }
        }

        val btnClose = ImageView(this).apply {
            setImageResource(R.drawable.ic_remote_close)
            setColorFilter(Color.parseColor("#FF5252"))
            setPadding(12, 8, 8, 8)
            setOnClickListener { finish() }
        }

        pill.addView(btnFlex)
        pill.addView(btnPopOverlay)
        pill.addView(btnAppGrid)
        pill.addView(btnBack)
        pill.addView(btnClose)
        root.addView(
            pill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = 16
                marginEnd = 16
            }
        )

        setContentView(root)

        val activeSession = ScrcpySession(ScrcpySession.nextPort())
        session = activeSession

        // Multitouch forwarding mapped directly to activeSession.videoWidth x videoHeight
        textureView.setOnTouchListener { view, event ->
            val viewW = view.width
            val viewH = view.height
            val devW = activeSession.videoWidth
            val devH = activeSession.videoHeight
            if (viewW <= 0 || viewH <= 0 || devW <= 0 || devH <= 0) return@setOnTouchListener true

            fun mapX(rawX: Float) = (rawX * devW / viewW).toInt()
            fun mapY(rawY: Float) = (rawY * devH / viewH).toInt()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val idx = event.actionIndex
                    activeSession.sendTouchBatch(
                        listOf(ScrcpyEngine.TouchPoint(0, event.getPointerId(idx).toLong(), mapX(event.getX(idx)), mapY(event.getY(idx))))
                    )
                }
                MotionEvent.ACTION_MOVE -> {
                    val batch = ArrayList<ScrcpyEngine.TouchPoint>(event.pointerCount)
                    for (i in 0 until event.pointerCount) {
                        batch.add(ScrcpyEngine.TouchPoint(2, event.getPointerId(i).toLong(), mapX(event.getX(i)), mapY(event.getY(i))))
                    }
                    activeSession.sendTouchBatch(batch)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    activeSession.sendTouchBatch(
                        listOf(ScrcpyEngine.TouchPoint(1, event.getPointerId(idx).toLong(), mapX(event.getX(idx)), mapY(event.getY(idx))))
                    )
                }
                MotionEvent.ACTION_CANCEL -> {
                    val batch = ArrayList<ScrcpyEngine.TouchPoint>(event.pointerCount)
                    for (i in 0 until event.pointerCount) {
                        batch.add(ScrcpyEngine.TouchPoint(1, event.getPointerId(i).toLong(), mapX(event.getX(i)), mapY(event.getY(i))))
                    }
                    activeSession.sendTouchBatch(batch)
                }
            }
            true
        }

        rootLayout.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if ((newW != oldW || newH != oldH) && newW > 0 && newH > 0) {
                if (!isFlexEnabled) {
                    updateTextureAspect()
                }
            }
        }

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                val s = Surface(st)
                surface = s
                if (sessionStarted) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && codec != null) {
                        try {
                            codec?.setOutputSurface(s)
                        } catch (e: Exception) {
                            Log.w(TAG, "setOutputSurface failed", e)
                        }
                    }
                    return
                }
                sessionStarted = true
                lifecycleScope.launch {
                    val (ok, err) = activeSession.startVirtualApp(newDisplaySpec, startAppPkg, maxSize, bitRate, flexDisplay = false)
                    if (ok && !isClosed) {
                        progressBar.visibility = View.GONE
                        updateTextureAspect()
                        rootLayout.post { updateTextureAspect() }
                        startDecoding(activeSession, s)
                    } else if (!isClosed) {
                        Toast.makeText(this@FreeformStreamActivity, "Stream failed: $err", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                // Handled by rootLayout.addOnLayoutChangeListener
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                // Do not stop the ScrcpySession here; Freeform windowing changes/minimize recreate surfaces.
                try {
                    surface?.release()
                } catch (_: Exception) {}
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun applyUnstretchedTransform(videoW: Int, videoH: Int) {
        val viewW = textureView.width
        val viewH = textureView.height
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return
        val scale = minOf(viewW.toFloat() / videoW, viewH.toFloat() / videoH)
        val sx = (videoW * scale) / viewW
        val sy = (videoH * scale) / viewH
        val matrix = Matrix()
        matrix.setScale(sx, sy, viewW / 2f, viewH / 2f)
        textureView.setTransform(matrix)
    }

    private fun updateTextureAspect() {
        val active = session ?: return
        val cw = rootLayout.width
        val ch = rootLayout.height
        if (cw <= 0 || ch <= 0) return

        if (isFlexEnabled || active.videoWidth <= 0 || active.videoHeight <= 0) {
            val lp = textureView.layoutParams as FrameLayout.LayoutParams
            if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT || lp.height != FrameLayout.LayoutParams.MATCH_PARENT) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.CENTER
                textureView.layoutParams = lp
            }
            return
        }

        val scale = minOf(cw.toFloat() / active.videoWidth, ch.toFloat() / active.videoHeight)
        val targetW = (active.videoWidth * scale).toInt().coerceAtLeast(1)
        val targetH = (active.videoHeight * scale).toInt().coerceAtLeast(1)
        val lp = textureView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            textureView.layoutParams = lp
        }
    }

    private fun startDecoding(activeSession: ScrcpySession, s: Surface) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val socket = activeSession.videoSocket ?: return@launch
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
                var configuredW = activeSession.videoWidth
                var configuredH = activeSession.videoHeight
                decodedWidth = configuredW
                decodedHeight = configuredH
                textureView.post { applyUnstretchedTransform(configuredW, configuredH) }
                var mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                mc.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, configuredW, configuredH), s, null, 0)
                mc.start()
                codec = mc

                var frameBuf = ByteArray(256 * 1024)
                val info = MediaCodec.BufferInfo()
                val flagConfig = 1L shl 63
                val flagKeyFrame = 1L shl 62
                var framePtsUs = 0L

                while (activeSession.isActive && !isClosed) {
                    val ptsAndFlags = dis.readLong()
                    val packetSize = dis.readInt()
                    if (packetSize <= 0 || packetSize > 16 * 1024 * 1024) break

                    if (packetSize > frameBuf.size) frameBuf = ByteArray(packetSize)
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

                    val targetW = activeSession.videoWidth
                    val targetH = activeSession.videoHeight
                    if (isConfig && (targetW != configuredW || targetH != configuredH)) {
                        val activeSurface = surface ?: s
                        try {
                            mc.stop()
                            mc.release()
                        } catch (_: Exception) {}
                        configuredW = targetW
                        configuredH = targetH
                        mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        mc.configure(
                            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, configuredW, configuredH),
                            activeSurface,
                            null,
                            0
                        )
                        mc.start()
                        codec = mc
                        decodedWidth = configuredW
                        decodedHeight = configuredH
                        textureView.post { applyUnstretchedTransform(configuredW, configuredH) }
                        Log.d(TAG, "Reconfigured Freeform MediaCodec to ${configuredW}x${configuredH}")
                    }

                    var queued = false
                    while (!queued && activeSession.isActive && !isClosed) {
                        drainCodec(mc, info)
                        val inIdx = mc.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf: ByteBuffer? = mc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(frameBuf, 0, packetSize)
                            mc.queueInputBuffer(inIdx, 0, packetSize, pts, codecFlags)
                            queued = true
                        }
                    }
                    drainCodec(mc, info)
                }
            } catch (e: Exception) {
                if (!isClosed) Log.e(TAG, "Decode error", e)
            }
        }
    }

    private fun drainCodec(mc: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = mc.outputFormat
                val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                if (w > 0 && h > 0) {
                    decodedWidth = w
                    decodedHeight = h
                    textureView.post { applyUnstretchedTransform(w, h) }
                    Log.d(TAG, "Freeform output format changed to ${w}x${h}")
                }
            } else if (outIdx >= 0) {
                mc.releaseOutputBuffer(outIdx, true)
            } else {
                break
            }
        }
    }

    private fun cleanup() {
        if (isClosed) return
        isClosed = true
        resizeDebounceJob?.cancel()
        session?.stop()
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Exception) {}
        try {
            surface?.release()
        } catch (_: Exception) {}
        codec = null
        surface = null
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanup()
    }
}
