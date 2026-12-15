package com.github.adbhelper.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.IBinder
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.adbhelper.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer

/**
 * Samsung One UI-style System Overlay Service using WindowManager (TYPE_APPLICATION_OVERLAY).
 * Draws floating phone app stream windows directly over the tablet launcher and other apps.
 */
class OverlayStreamService : Service() {

    companion object {
        private const val TAG = "OverlayStreamService"
        private const val CHANNEL_ID = "overlay_stream_channel"
        private const val NOTIF_ID = 4041
    }

    private lateinit var windowManager: WindowManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val activeOverlays = mutableListOf<OverlayWindowHolder>()
    private var appGridRoot: View? = null

    data class OverlayWindowHolder(
        val rootView: View,
        val contentFrame: FrameLayout,
        val params: WindowManager.LayoutParams,
        var session: ScrcpySession,
        var textureView: TextureView,
        var touchListener: View.OnTouchListener? = null,
        val progressBar: ProgressBar,
        val pkg: String,
        val dpi: Int,
        val maxSize: Int,
        val bitRate: Int,
        val isFlexMode: Boolean,
        var savedWidth: Int,
        var savedHeight: Int,
        var decodedWidth: Int = 0,
        var decodedHeight: Int = 0,
        var isPhoneScreenOff: Boolean = false,
        var isMaximized: Boolean = false,
        var snapState: Int = 0, // 0=free/center, 1=left, 2=right
        var preMaxX: Int = 0,
        var preMaxY: Int = 0,
        var preMaxW: Int = 0,
        var preMaxH: Int = 0,
        var codec: MediaCodec? = null,
        var surface: Surface? = null,
        var decodeJob: kotlinx.coroutines.Job? = null,
        @Volatile var isClosed: Boolean = false
    )

    private fun applyUnstretchedTransform(tv: TextureView, videoW: Int, videoH: Int) {
        val viewW = tv.width
        val viewH = tv.height
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return
        val scale = minOf(viewW.toFloat() / videoW, viewH.toFloat() / videoH)
        val sx = (videoW * scale) / viewW
        val sy = (videoH * scale) / viewH
        val matrix = Matrix()
        matrix.setScale(sx, sy, viewW / 2f, viewH / 2f)
        tv.setTransform(matrix)
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForegroundCompat()
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Floating App Streams",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenADB Floating Windows")
            .setContentText("Streaming phone apps as system overlays")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY

        val target = intent.getStringExtra("TARGET") ?: ""
        if (target.isNotEmpty()) {
            AdbEngine.currentTarget = target
        }

        if (intent.getBooleanExtra("EXTRA_OPEN_APP_GRID", false)) {
            toggleAppGridLauncher()
            return START_STICKY
        }

        val pkg = intent.getStringExtra("EXTRA_START_APP") ?: return START_STICKY
        val label = intent.getStringExtra("EXTRA_APP_LABEL") ?: pkg
        val newDisplaySpec = intent.getStringExtra("EXTRA_NEW_DISPLAY") ?: ""
        val isFreeResize = intent.getBooleanExtra("EXTRA_FREE_RESIZE", false)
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

        addOverlayWindow(pkg, label, newDisplaySpec, isFreeResize, maxSize, bitRate)
        return START_STICKY
    }

    private fun addOverlayWindow(
        pkg: String,
        label: String,
        newDisplaySpec: String,
        isFlexMode: Boolean,
        maxSize: Int,
        bitRate: Int
    ) {
        val screenDm = resources.displayMetrics
        val density = screenDm.density
        val titleBarPx = (36 * density).toInt()
        val rawW = if (!isFlexMode && newDisplaySpec.isEmpty()) (310 * density).toInt() else (420 * density).toInt()
        val rawH = if (!isFlexMode && newDisplaySpec.isEmpty()) (600 * density).toInt() else (520 * density).toInt()
        val initW = rawW.coerceAtMost((screenDm.widthPixels * 0.85f).toInt()).coerceAtLeast((180 * density).toInt())
        val initH = rawH.coerceAtMost((screenDm.heightPixels * 0.78f).toInt()).coerceAtLeast((240 * density).toInt())
        val offset = (activeOverlays.size % 5) * (24 * density).toInt()

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            initW,
            initH,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (48 * density).toInt() + offset
            y = (48 * density).toInt() + offset
            windowAnimations = 0
            try {
                val f = WindowManager.LayoutParams::class.java.getField("privateFlags")
                f.setInt(this, f.getInt(this) or 0x00000040) // PRIVATE_FLAG_NO_MOVE_ANIMATION
            } catch (_: Throwable) {}
        }

        val root = LayoutInflater.from(this).inflate(R.layout.view_samsung_overlay, null)
        val overlayCard = root.findViewById<View>(R.id.overlayCard)
        val overlayBubble = root.findViewById<View>(R.id.overlayBubble)
        val pillHeader = root.findViewById<View>(R.id.overlayPillHeader)
        val pillMenu = root.findViewById<View>(R.id.overlayPillMenu)
        val header = root.findViewById<View>(R.id.overlayHeader)
        val ivIcon = root.findViewById<ImageView>(R.id.ivOverlayIcon)
        val ivBubbleIcon = root.findViewById<ImageView>(R.id.ivBubbleIcon)
        val tvTitle = root.findViewById<TextView>(R.id.tvOverlayTitle)
        val tvFlex = root.findViewById<TextView>(R.id.tvOverlayFlexBadge)
        val btnToPill = root.findViewById<View>(R.id.btnOverlayToPill)
        val btnBack = root.findViewById<View>(R.id.btnOverlayBack)
        val btnScreenPower = root.findViewById<ImageView>(R.id.btnOverlayScreenPower)
        val btnSnap = root.findViewById<ImageView>(R.id.btnOverlaySnap)
        val btnMin = root.findViewById<View>(R.id.btnOverlayMinimize)
        val btnMax = root.findViewById<ImageView>(R.id.btnOverlayMaximize)
        val btnClose = root.findViewById<View>(R.id.btnOverlayClose)
        val btnPillToTraditional = root.findViewById<View>(R.id.btnPillToTraditional)
        val btnPillBack = root.findViewById<View>(R.id.btnPillBack)
        val btnPillScreenPower = root.findViewById<ImageView>(R.id.btnPillScreenPower)
        val btnPillSnap = root.findViewById<ImageView>(R.id.btnPillSnap)
        val btnPillMin = root.findViewById<View>(R.id.btnPillMinimize)
        val btnPillMax = root.findViewById<ImageView>(R.id.btnPillMaximize)
        val btnPillClose = root.findViewById<View>(R.id.btnPillClose)
        val lockPanel = root.findViewById<View>(R.id.overlayLockPanel)
        val tvLockStatus = root.findViewById<TextView>(R.id.tvOverlayLockStatus)
        val btnWake = root.findViewById<View>(R.id.btnOverlayWake)
        val llPinRow = root.findViewById<View>(R.id.llOverlayPinRow)
        val etPin = root.findViewById<android.widget.EditText>(R.id.etOverlayPin)
        val btnUnlock = root.findViewById<View>(R.id.btnOverlayUnlock)
        val content = root.findViewById<FrameLayout>(R.id.overlayContent)
        val textureView = root.findViewById<TextureView>(R.id.overlayTextureView).apply {
            isOpaque = false
        }
        val progress = root.findViewById<ProgressBar>(R.id.overlayProgress)
        val resizeGrip = root.findViewById<View>(R.id.overlayResizeGrip)
        val resizeGripBL = root.findViewById<View>(R.id.overlayResizeGripBL)
        val resizeGripTL = root.findViewById<View>(R.id.overlayResizeGripTL)
        val resizeGripTR = root.findViewById<View>(R.id.overlayResizeGripTR)
        val resizeEdgeLeft = root.findViewById<View>(R.id.overlayResizeEdgeLeft)
        val resizeEdgeRight = root.findViewById<View>(R.id.overlayResizeEdgeRight)
        val resizeEdgeBottom = root.findViewById<View>(R.id.overlayResizeEdgeBottom)
        val resizeEdgeTop = root.findViewById<View>(R.id.overlayResizeEdgeTop)

        tvTitle.text = label
        tvFlex.visibility = View.GONE
        val iconBmp = AppMetaCache.getIcon(this, pkg)
        if (iconBmp != null) {
            ivIcon.setImageBitmap(iconBmp)
            ivBubbleIcon.setImageBitmap(iconBmp)
        }

        val dpiVal = newDisplaySpec.substringAfter("/", "200").toIntOrNull() ?: 200
        val session = ScrcpySession(ScrcpySession.nextPort())
        val holder = OverlayWindowHolder(
            rootView = root,
            contentFrame = content,
            params = params,
            session = session,
            textureView = textureView,
            progressBar = progress,
            pkg = pkg,
            dpi = dpiVal,
            maxSize = maxSize,
            bitRate = bitRate,
            isFlexMode = isFlexMode,
            savedWidth = initW,
            savedHeight = initH
        )
        activeOverlays.add(holder)
        windowManager.addView(root, params)

        textureView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val prevW = oldRight - oldLeft
            val prevH = oldBottom - oldTop
            if (newW == prevW && newH == prevH) return@addOnLayoutChangeListener
            val vw = if (holder.session.videoWidth > 0) holder.session.videoWidth else holder.decodedWidth
            val vh = if (holder.session.videoHeight > 0) holder.session.videoHeight else holder.decodedHeight
            applyUnstretchedTransform(holder.textureView, vw, vh)
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val statusBarPx = (24 * density).toInt()
        val minPx = (180 * density).toInt()
        val edgeSnapPx = (28 * density).toInt()
        val cornerSnapPx = (64 * density).toInt()
        val marginPx = (8 * density).toInt()
        val unsnapThresholdPx = (18 * density).toInt()

        fun halfDisplayBounds(cw: Int, ch: Int): Pair<Int, Int> {
            val w = (cw * 0.50f).toInt().coerceAtLeast(minPx)
            val h = ((ch - statusBarPx) * 0.55f).toInt().coerceAtLeast(minPx)
            return w to h
        }

        fun applyWindowBounds(x: Int, y: Int, w: Int, h: Int) {
            params.x = x
            params.y = y
            params.width = w
            params.height = h
            try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
            if (isFlexMode && holder.decodedWidth > 0 && holder.decodedHeight > 0) {
                val contentH = (h - titleBarPx).coerceAtLeast(minPx)
                val targetW = w.coerceAtLeast(minPx)
                if (kotlin.math.abs(targetW - holder.decodedWidth) > 24 ||
                    kotlin.math.abs(contentH - holder.decodedHeight) > 24
                ) {
                    restartOverlayAtNewSize(holder, targetW, contentH)
                }
            }
        }

        // Drag header to move floating window + drag-to-edge snapping (20ms paced to prevent WMS IPC backlog)
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var lastMoveUpdateMs = 0L
        var ghostContainer: FrameLayout? = null
        var ghostBox: FrameLayout? = null
        var activeSnapZone = 0 // 0=none, 1=left, 2=right, 3=max, 4=TL, 5=TR, 6=BL, 7=BR

        fun showGhostOutline(x: Int, y: Int, w: Int, h: Int) {
            if (ghostContainer == null) {
                val container = FrameLayout(this).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                }
                val boxBg = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 12 * density
                    setColor(0x284CAF50)
                    setStroke((2 * density).toInt().coerceAtLeast(2), 0xDD4CAF50.toInt())
                }
                val box = FrameLayout(this).apply {
                    background = boxBg
                }
                val centerIcon = ImageView(this).apply {
                    val iconSize = (48 * density).toInt()
                    layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    alpha = 0.9f
                    if (iconBmp != null) setImageBitmap(iconBmp)
                    else setImageResource(android.R.drawable.sym_def_app_icon)
                }
                box.addView(centerIcon)
                container.addView(box, FrameLayout.LayoutParams(w, h).apply {
                    leftMargin = x
                    topMargin = y
                })
                val gp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    layoutType,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    windowAnimations = 0
                }
                try {
                    windowManager.addView(container, gp)
                    ghostContainer = container
                    ghostBox = box
                } catch (_: Exception) {}
            } else {
                val box = ghostBox ?: return
                val lp = box.layoutParams as? FrameLayout.LayoutParams ?: return
                if (lp.width != w || lp.height != h || lp.leftMargin != x || lp.topMargin != y) {
                    lp.width = w
                    lp.height = h
                    lp.leftMargin = x
                    lp.topMargin = y
                    box.layoutParams = lp
                }
            }
        }

        fun hideGhostOutline() {
            val c = ghostContainer ?: return
            ghostContainer = null
            ghostBox = null
            try { windowManager.removeView(c) } catch (_: Exception) {}
        }

        val overlayPrefs = getSharedPreferences("adb_helper_prefs", MODE_PRIVATE)
        fun applyHeaderStyle(traditional: Boolean) {
            overlayPrefs.edit().putBoolean("overlay_traditional_bar", traditional).apply()
            header.visibility = if (traditional) View.VISIBLE else View.GONE
            pillHeader.visibility = if (traditional) View.GONE else View.VISIBLE
            pillMenu.visibility = View.GONE
        }
        applyHeaderStyle(overlayPrefs.getBoolean("overlay_traditional_bar", false))

        fun attachHeaderDrag(dragView: View, isPillHandle: Boolean) {
            var dStartX = 0
            var dStartY = 0
            var dTouchX = 0f
            var dTouchY = 0f
            var dLastMoveMs = 0L
            var moved = false
            dragView.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dStartX = params.x
                        dStartY = params.y
                        dTouchX = event.rawX
                        dTouchY = event.rawY
                        dLastMoveMs = 0L
                        activeSnapZone = 0
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dxTotal = event.rawX - dTouchX
                        val dyTotal = event.rawY - dTouchY
                        if (kotlin.math.abs(dxTotal) > 8 || kotlin.math.abs(dyTotal) > 8) {
                            moved = true
                            if (pillMenu.visibility == View.VISIBLE) pillMenu.visibility = View.GONE
                        }
                        if ((holder.snapState != 0 || holder.isMaximized) &&
                            (kotlin.math.abs(dxTotal) > unsnapThresholdPx || kotlin.math.abs(dyTotal) > unsnapThresholdPx)
                        ) {
                            val curDm = resources.displayMetrics
                            val (halfW, halfH) = halfDisplayBounds(curDm.widthPixels, curDm.heightPixels)
                            holder.snapState = 0
                            holder.isMaximized = false
                            val newX = (event.rawX - halfW / 2f).toInt().coerceIn(0, (curDm.widthPixels - halfW).coerceAtLeast(0))
                            val newY = (event.rawY - titleBarPx / 2f).toInt().coerceAtLeast(statusBarPx)
                            dStartX = newX
                            dStartY = newY
                            dTouchX = event.rawX
                            dTouchY = event.rawY
                            applyWindowBounds(newX, newY, halfW, halfH)
                            return@setOnTouchListener true
                        }
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - dLastMoveMs >= 16L) {
                            dLastMoveMs = now
                            params.x = dStartX + dxTotal.toInt()
                            params.y = (dStartY + dyTotal.toInt()).coerceAtLeast(statusBarPx)
                            try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                        }
                        val curDm = resources.displayMetrics
                        val cw = curDm.widthPixels
                        val ch = curDm.heightPixels
                        val rx = event.rawX
                        val ry = event.rawY
                        val halfW = (cw / 2) - (marginPx * 2)
                        val fullH = ch - statusBarPx - (marginPx * 2)
                        val halfH = (fullH / 2) - marginPx
                        val bottomY = statusBarPx + marginPx + halfH + (marginPx * 2)
                        when {
                            rx < cornerSnapPx && ry < statusBarPx + cornerSnapPx -> {
                                activeSnapZone = 4
                                showGhostOutline(marginPx, statusBarPx + marginPx, halfW, halfH)
                            }
                            rx > cw - cornerSnapPx && ry < statusBarPx + cornerSnapPx -> {
                                activeSnapZone = 5
                                showGhostOutline((cw / 2) + marginPx, statusBarPx + marginPx, halfW, halfH)
                            }
                            rx < cornerSnapPx && ry > ch - cornerSnapPx -> {
                                activeSnapZone = 6
                                showGhostOutline(marginPx, bottomY, halfW, halfH)
                            }
                            rx > cw - cornerSnapPx && ry > ch - cornerSnapPx -> {
                                activeSnapZone = 7
                                showGhostOutline((cw / 2) + marginPx, bottomY, halfW, halfH)
                            }
                            rx < edgeSnapPx -> {
                                activeSnapZone = 1
                                showGhostOutline(marginPx, statusBarPx + marginPx, halfW, fullH)
                            }
                            rx > cw - edgeSnapPx -> {
                                activeSnapZone = 2
                                showGhostOutline((cw / 2) + marginPx, statusBarPx + marginPx, halfW, fullH)
                            }
                            ry < statusBarPx + edgeSnapPx -> {
                                activeSnapZone = 3
                                showGhostOutline(marginPx, statusBarPx + marginPx, cw - (marginPx * 2), fullH)
                            }
                            else -> {
                                if (activeSnapZone != 0) {
                                    activeSnapZone = 0
                                    hideGhostOutline()
                                }
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        hideGhostOutline()
                        if (isPillHandle && !moved && event.actionMasked == MotionEvent.ACTION_UP) {
                            pillMenu.visibility = if (pillMenu.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                            pillMenu.bringToFront()
                            return@setOnTouchListener true
                        }
                        val zone = if (event.actionMasked == MotionEvent.ACTION_UP) activeSnapZone else 0
                        activeSnapZone = 0
                        if (zone == 0) {
                            params.x = dStartX + (event.rawX - dTouchX).toInt()
                            params.y = (dStartY + (event.rawY - dTouchY).toInt()).coerceAtLeast(statusBarPx)
                            try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                        } else {
                            val curDm = resources.displayMetrics
                            val cw = curDm.widthPixels
                            val ch = curDm.heightPixels
                            val halfW = (cw / 2) - (marginPx * 2)
                            val fullH = ch - statusBarPx - (marginPx * 2)
                            val halfH = (fullH / 2) - marginPx
                            val bottomY = statusBarPx + marginPx + halfH + (marginPx * 2)
                            when (zone) {
                                1 -> {
                                    holder.isMaximized = false
                                    holder.snapState = 1
                                    applyWindowBounds(marginPx, statusBarPx + marginPx, halfW, fullH)
                                }
                                2 -> {
                                    holder.isMaximized = false
                                    holder.snapState = 2
                                    applyWindowBounds((cw / 2) + marginPx, statusBarPx + marginPx, halfW, fullH)
                                }
                                3 -> {
                                    holder.preMaxX = dStartX
                                    holder.preMaxY = dStartY
                                    holder.preMaxW = params.width
                                    holder.preMaxH = params.height
                                    holder.isMaximized = true
                                    holder.snapState = 0
                                    applyWindowBounds(marginPx, statusBarPx + marginPx, cw - (marginPx * 2), fullH)
                                }
                                4 -> {
                                    holder.isMaximized = false
                                    holder.snapState = 4
                                    applyWindowBounds(marginPx, statusBarPx + marginPx, halfW, halfH)
                                }
                                5 -> {
                                    holder.isMaximized = false
                                    holder.snapState = 5
                                    applyWindowBounds((cw / 2) + marginPx, statusBarPx + marginPx, halfW, halfH)
                                }
                                6 -> {
                                    holder.isMaximized = false
                                    holder.snapState = 6
                                    applyWindowBounds(marginPx, bottomY, halfW, halfH)
                                }
                                7 -> {
                                    holder.isMaximized = false
                                    holder.snapState = 7
                                    applyWindowBounds((cw / 2) + marginPx, bottomY, halfW, halfH)
                                }
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        attachHeaderDrag(header, isPillHandle = false)
        attachHeaderDrag(pillHeader, isPillHandle = true)

        fun doMinimize() {
            pillMenu.visibility = View.GONE
            holder.savedWidth = params.width
            holder.savedHeight = params.height
            overlayCard.visibility = View.GONE
            overlayBubble.visibility = View.VISIBLE
            params.width = WindowManager.LayoutParams.WRAP_CONTENT
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            windowManager.updateViewLayout(root, params)
        }

        btnMin.setOnClickListener { doMinimize() }
        btnPillMin.setOnClickListener { doMinimize() }

        // Drag or tap bubble to restore
        var bStartX = 0
        var bStartY = 0
        var bTouchX = 0f
        var bTouchY = 0f
        var bMoved = false
        overlayBubble.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    bStartX = params.x
                    bStartY = params.y
                    bTouchX = event.rawX
                    bTouchY = event.rawY
                    bMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - bTouchX).toInt()
                    val dy = (event.rawY - bTouchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) bMoved = true
                    params.x = bStartX + dx
                    params.y = bStartY + dy
                    windowManager.updateViewLayout(root, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!bMoved) {
                        overlayBubble.visibility = View.GONE
                        overlayCard.visibility = View.VISIBLE
                        params.width = holder.savedWidth
                        params.height = holder.savedHeight
                        windowManager.updateViewLayout(root, params)
                    }
                    true
                }
                else -> false
            }
        }

        fun doBack() {
            pillMenu.visibility = View.GONE
            holder.session.sendKeycode(4)
        }
        fun doClose() {
            pillMenu.visibility = View.GONE
            closeOverlay(holder)
        }
        fun doToggleScreenPower() {
            pillMenu.visibility = View.GONE
            val nextOff = !holder.isPhoneScreenOff
            holder.isPhoneScreenOff = nextOff
            holder.session.setDisplayPower(!nextOff)
            val tintColor = if (nextOff) 0xFFFFA000.toInt() else 0xFFD0D0D0.toInt()
            btnScreenPower.setColorFilter(tintColor)
            btnPillScreenPower.setColorFilter(tintColor)
            Toast.makeText(
                this,
                if (nextOff) "Phone screen turned OFF" else "Phone screen turned ON",
                Toast.LENGTH_SHORT
            ).show()
        }
        fun doSnap() {
            pillMenu.visibility = View.GONE
            val curDm = resources.displayMetrics
            val cw = curDm.widthPixels
            val ch = curDm.heightPixels
            val fullH = ch - statusBarPx - (marginPx * 2)
            val halfW = (cw / 2) - (marginPx * 2)
            holder.isMaximized = false
            when (holder.snapState) {
                0 -> {
                    holder.savedWidth = params.width
                    holder.savedHeight = params.height
                    holder.snapState = 1
                    applyWindowBounds(marginPx, statusBarPx + marginPx, halfW, fullH)
                }
                1 -> {
                    holder.snapState = 2
                    applyWindowBounds((cw / 2) + marginPx, statusBarPx + marginPx, halfW, fullH)
                }
                else -> {
                    holder.snapState = 0
                    val (rw, rh) = halfDisplayBounds(cw, ch)
                    applyWindowBounds(((cw - rw) / 2).coerceAtLeast(0), ((ch - rh) / 2).coerceAtLeast(statusBarPx), rw, rh)
                }
            }
        }
        fun doMaximize() {
            pillMenu.visibility = View.GONE
            val curDm = resources.displayMetrics
            val cw = curDm.widthPixels
            val ch = curDm.heightPixels
            if (!holder.isMaximized) {
                holder.preMaxX = params.x
                holder.preMaxY = params.y
                holder.preMaxW = params.width
                holder.preMaxH = params.height
                holder.isMaximized = true
                holder.snapState = 0
                applyWindowBounds(marginPx, statusBarPx + marginPx, cw - (marginPx * 2), ch - statusBarPx - (marginPx * 2))
            } else {
                holder.isMaximized = false
                val rw = holder.preMaxW.coerceAtLeast(minPx)
                val rh = holder.preMaxH.coerceAtLeast(minPx)
                applyWindowBounds(holder.preMaxX, holder.preMaxY.coerceAtLeast(statusBarPx), rw, rh)
            }
        }

        btnToPill.setOnClickListener { applyHeaderStyle(false) }
        btnPillToTraditional.setOnClickListener { applyHeaderStyle(true) }
        btnBack.setOnClickListener { doBack() }
        btnPillBack.setOnClickListener { doBack() }
        btnClose.setOnClickListener { doClose() }
        btnPillClose.setOnClickListener { doClose() }
        btnScreenPower.setOnClickListener { doToggleScreenPower() }
        btnPillScreenPower.setOnClickListener { doToggleScreenPower() }
        btnSnap.setOnClickListener { doSnap() }
        btnPillSnap.setOnClickListener { doSnap() }
        btnMax.setOnClickListener { doMaximize() }
        btnPillMax.setOnClickListener { doMaximize() }

        fun setOverlayFocusable(focusable: Boolean) {
            if (focusable) {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            } else {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
        }

        suspend fun checkPhoneAsleepOrLocked(): Pair<Boolean, Boolean> {
            val out = withContext(Dispatchers.IO) {
                AdbEngine.shell(
                    "dumpsys power | grep -E 'mWakefulness=|Display Power:'; " +
                        "dumpsys window policy | grep -E 'isStatusBarKeyguard|mDreamingLockscreen|showing='"
                )
            }
            val asleep = out.contains("mWakefulness=Asleep", ignoreCase = true) ||
                out.contains("mWakefulness=Dozing", ignoreCase = true) ||
                out.contains("state=OFF", ignoreCase = true)
            val locked = out.contains("isStatusBarKeyguard=true", ignoreCase = true) ||
                out.contains("mDreamingLockscreen=true", ignoreCase = true) ||
                out.contains("showing=true", ignoreCase = true)
            return asleep to locked
        }

        fun updateLockUi(asleep: Boolean, locked: Boolean) {
            if (asleep || locked) {
                lockPanel.visibility = View.VISIBLE
                tvLockStatus.text = if (locked) "Phone is locked" else "Phone screen is asleep"
                llPinRow.visibility = if (locked) View.VISIBLE else View.GONE
                setOverlayFocusable(locked)
            } else {
                lockPanel.visibility = View.GONE
                llPinRow.visibility = View.GONE
                etPin.text?.clear()
                setOverlayFocusable(false)
            }
        }

        btnWake.setOnClickListener {
            serviceScope.launch {
                tvLockStatus.text = "Waking phone..."
                withContext(Dispatchers.IO) {
                    AdbEngine.shell("input keyevent 224; sleep 0.3; input swipe 500 1600 500 500 200")
                }
                val (asleep, locked) = checkPhoneAsleepOrLocked()
                updateLockUi(asleep, locked)
                if (!asleep && !locked && pkg.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        AdbEngine.shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1")
                    }
                }
            }
        }

        btnUnlock.setOnClickListener {
            val pin = etPin.text?.toString().orEmpty()
            if (pin.isEmpty()) {
                Toast.makeText(this, "Enter PIN or password", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            etPin.text?.clear()
            serviceScope.launch {
                tvLockStatus.text = "Unlocking..."
                val escaped = pin.replace("\\", "\\\\").replace(" ", "%s").replace("'", "\\'")
                withContext(Dispatchers.IO) {
                    AdbEngine.shell(
                        "input keyevent 224; sleep 0.3; input swipe 500 1600 500 500 200; " +
                            "sleep 0.3; input text '$escaped'; input keyevent 66"
                    )
                }
                kotlinx.coroutines.delay(500)
                val (asleep, locked) = checkPhoneAsleepOrLocked()
                updateLockUi(asleep, locked)
                if (!asleep && !locked && pkg.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        AdbEngine.shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1")
                    }
                } else if (locked) {
                    tvLockStatus.text = "Incorrect PIN/password or still locked"
                }
            }
        }

        // Corner resize grip (rStartW/rStartH)
        resizeGrip.bringToFront()
        resizeGripBL.bringToFront()
        resizeEdgeLeft.bringToFront()
        resizeEdgeRight.bringToFront()
        resizeEdgeBottom.bringToFront()

        // hDir: -1=left, 0=none, +1=right; vDir: -1=top, 0=none, +1=bottom
        fun attachEdgeOrCornerResize(grip: View, hDir: Int, vDir: Int) {
            var rStartX = 0
            var rStartY = 0
            var rStartW = 0
            var rStartH = 0
            var rRight = 0
            var rBottom = 0
            var rTouchX = 0f
            var rTouchY = 0f

            fun computeBounds(rawX: Float, rawY: Float): IntArray {
                val curDm = resources.displayMetrics
                val cw = curDm.widthPixels
                val ch = curDm.heightPixels
                val dx = (rawX - rTouchX).toInt()
                val dy = (rawY - rTouchY).toInt()

                if (isFlexMode) {
                    var newX = rStartX
                    var newW = rStartW
                    if (hDir < 0) {
                        newX = (rStartX + dx).coerceIn(0, (rRight - minPx).coerceAtLeast(0))
                        newW = (rRight - newX).coerceAtLeast(minPx)
                    } else if (hDir > 0) {
                        newW = (rStartW + dx).coerceIn(minPx, (cw - rStartX).coerceAtLeast(minPx))
                    }

                    var newY = rStartY
                    var newH = rStartH
                    if (vDir < 0) {
                        newY = (rStartY + dy).coerceIn(statusBarPx, (rBottom - minPx).coerceAtLeast(statusBarPx))
                        newH = (rBottom - newY).coerceAtLeast(minPx)
                    } else if (vDir > 0) {
                        newH = (rStartH + dy).coerceIn(minPx, (ch - rStartY).coerceAtLeast(minPx))
                    }
                    return intArrayOf(newX, newY, newW, newH)
                } else {
                    val vw = holder.session.videoWidth.coerceAtLeast(1)
                    val vh = holder.session.videoHeight.coerceAtLeast(1)
                    val maxW = when {
                        hDir < 0 -> rRight.coerceAtLeast(minPx)
                        else -> (cw - rStartX).coerceAtLeast(minPx)
                    }
                    val maxH = when {
                        vDir < 0 -> (rBottom - statusBarPx).coerceAtLeast(minPx)
                        else -> (ch - rStartY).coerceAtLeast(minPx)
                    }
                    val maxContentH = (maxH - titleBarPx).coerceAtLeast(minPx)
                    val startContentH = (rStartH - titleBarPx).coerceAtLeast(1)
                    val scaleX = when {
                        hDir < 0 -> (rStartW - dx.toFloat()) / rStartW.coerceAtLeast(1)
                        hDir > 0 -> (rStartW + dx.toFloat()) / rStartW.coerceAtLeast(1)
                        else -> 0f
                    }
                    val scaleY = when {
                        vDir < 0 -> (startContentH - dy.toFloat()) / startContentH
                        vDir > 0 -> (startContentH + dy.toFloat()) / startContentH
                        else -> 0f
                    }
                    val scale = when {
                        hDir != 0 && vDir == 0 -> scaleX
                        hDir == 0 && vDir != 0 -> scaleY
                        else -> if (kotlin.math.abs(scaleX - 1f) >= kotlin.math.abs(scaleY - 1f)) scaleX else scaleY
                    }
                    var newW = (rStartW * scale).toInt().coerceIn(minPx, maxW)
                    var contentH = (newW.toFloat() * vh / vw).toInt()
                    if (contentH > maxContentH) {
                        contentH = maxContentH
                        newW = (contentH.toFloat() * vw / vh).toInt().coerceIn(minPx, maxW)
                    }
                    val newH = (contentH + titleBarPx).coerceAtLeast(minPx)
                    val newX = if (hDir < 0) (rRight - newW).coerceAtLeast(0) else rStartX
                    val newY = if (vDir < 0) (rBottom - newH).coerceAtLeast(statusBarPx) else rStartY
                    return intArrayOf(newX, newY, newW, newH)
                }
            }

            grip.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        rStartX = params.x
                        rStartY = params.y
                        rStartW = params.width
                        rStartH = params.height
                        rRight = rStartX + rStartW
                        rBottom = rStartY + rStartH
                        rTouchX = event.rawX
                        rTouchY = event.rawY
                        overlayCard.visibility = View.INVISIBLE
                        showGhostOutline(rStartX, rStartY, rStartW, rStartH)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val b = computeBounds(event.rawX, event.rawY)
                        showGhostOutline(b[0], b[1], b[2], b[3])
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        hideGhostOutline()
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            val b = computeBounds(event.rawX, event.rawY)
                            holder.snapState = 0
                            holder.isMaximized = false
                            params.x = b[0]
                            params.y = b[1]
                            params.width = b[2]
                            params.height = b[3]
                            holder.savedWidth = b[2]
                            holder.savedHeight = b[3]
                            try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                            if (isFlexMode && pkg.isNotEmpty() && holder.session.isActive) {
                                val contentW = b[2].coerceAtLeast(240)
                                val contentH = (b[3] - titleBarPx).coerceAtLeast(240)
                                val targetLong = if (maxSize > 0) maxSize else 960
                                val scale = targetLong.toFloat() / maxOf(contentW, contentH)
                                val rw = ((contentW * scale).toInt().coerceIn(240, 1920)) and 7.inv()
                                val rh = ((contentH * scale).toInt().coerceIn(240, 1920)) and 7.inv()
                                holder.session.resizeDisplay(rw, rh)
                            }
                        }
                        overlayCard.visibility = View.VISIBLE
                        true
                    }
                    else -> false
                }
            }
        }

        // 4 Corners
        attachEdgeOrCornerResize(resizeGrip, hDir = 1, vDir = 1)
        attachEdgeOrCornerResize(resizeGripBL, hDir = -1, vDir = 1)
        attachEdgeOrCornerResize(resizeGripTL, hDir = -1, vDir = -1)
        attachEdgeOrCornerResize(resizeGripTR, hDir = 1, vDir = -1)
        // 4 Sides
        attachEdgeOrCornerResize(resizeEdgeLeft, hDir = -1, vDir = 0)
        attachEdgeOrCornerResize(resizeEdgeRight, hDir = 1, vDir = 0)
        attachEdgeOrCornerResize(resizeEdgeBottom, hDir = 0, vDir = 1)
        attachEdgeOrCornerResize(resizeEdgeTop, hDir = 0, vDir = -1)

        // Multitouch forwarding (accounts for unstretched letterbox transform)
        val touchListener = View.OnTouchListener { view, event ->
            val curSession = holder.session
            val viewW = view.width.toFloat()
            val viewH = view.height.toFloat()
            val devW = curSession.videoWidth
            val devH = curSession.videoHeight
            if (viewW <= 0f || viewH <= 0f || devW <= 0 || devH <= 0) return@OnTouchListener true

            val scale = minOf(viewW / devW, viewH / devH)
            val drawnW = devW * scale
            val drawnH = devH * scale
            val offX = (viewW - drawnW) / 2f
            val offY = (viewH - drawnH) / 2f

            fun mapX(rawX: Float) = (((rawX - offX) / drawnW) * devW).toInt().coerceIn(0, devW - 1)
            fun mapY(rawY: Float) = (((rawY - offY) / drawnH) * devH).toInt().coerceIn(0, devH - 1)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val idx = event.actionIndex
                    curSession.sendTouchBatch(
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
                    curSession.sendTouchBatch(batch)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    curSession.sendTouchBatch(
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
                    curSession.sendTouchBatch(batch)
                }
            }
            true
        }
        holder.touchListener = touchListener
        textureView.setOnTouchListener(touchListener)

        var sessionStarted = false
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                val s = Surface(st)
                holder.surface = s
                if (sessionStarted) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && holder.codec != null) {
                        try {
                            holder.codec?.setOutputSurface(s)
                        } catch (_: Exception) {}
                    }
                    return
                }
                sessionStarted = true
                serviceScope.launch {
                    val useFlex = isFlexMode && pkg.isNotEmpty()
                    val (ok, err) = session.startVirtualApp(newDisplaySpec, pkg, maxSize, bitRate, flexDisplay = useFlex)
                    if (ok && !holder.isClosed) {
                        progress.visibility = View.GONE
                        val vw = session.videoWidth.coerceAtLeast(1)
                        val vh = session.videoHeight.coerceAtLeast(1)
                        val maxW = screenW * 0.80f
                        val maxH = (screenH * 0.80f) - titleBarPx
                        val scale = minOf(maxW / vw, maxH / vh)
                        val targetW = (vw * scale).toInt().coerceAtLeast(minPx)
                        val targetH = (vh * scale).toInt() + titleBarPx
                        params.width = targetW
                        params.height = targetH
                        params.x = (((screenW - targetW) / 2) + offset).coerceIn(0, (screenW - targetW).coerceAtLeast(0))
                        params.y = (((screenH - targetH) / 2) + offset).coerceIn(statusBarPx, (screenH - targetH).coerceAtLeast(statusBarPx))
                        holder.savedWidth = params.width
                        holder.savedHeight = params.height
                        try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                        startDecoding(holder, s)
                        val (asleep, locked) = checkPhoneAsleepOrLocked()
                        updateLockUi(asleep, locked)
                    } else if (!holder.isClosed) {
                        Toast.makeText(this@OverlayStreamService, "Overlay failed: $err", Toast.LENGTH_SHORT).show()
                        closeOverlay(holder)
                    }
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                val dw = if (holder.decodedWidth > 0) holder.decodedWidth else holder.session.videoWidth
                val dh = if (holder.decodedHeight > 0) holder.decodedHeight else holder.session.videoHeight
                if (dw > 0 && dh > 0) {
                    applyUnstretchedTransform(textureView, dw, dh)
                }
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                try { holder.surface?.release() } catch (_: Exception) {}
                holder.surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun restartOverlayAtNewSize(holder: OverlayWindowHolder, newW: Int, newH: Int) {
        if (holder.isClosed) return
        holder.progressBar.visibility = View.VISIBLE
        holder.decodeJob?.cancel()
        holder.session.stop()
        try {
            holder.codec?.stop()
            holder.codec?.release()
        } catch (_: Exception) {}
        holder.codec = null

        val newSpec = "${newW}x${newH}/${holder.dpi}"
        val newSession = ScrcpySession(ScrcpySession.nextPort())
        holder.session = newSession

        serviceScope.launch {
            val (ok, err) = newSession.startVirtualApp(newSpec, holder.pkg, holder.maxSize, holder.bitRate, flexDisplay = false)
            if (holder.isClosed) {
                newSession.stop()
                return@launch
            }
            if (ok) {
                holder.progressBar.visibility = View.GONE
                val surface = holder.surface
                if (surface != null) {
                    startDecoding(holder, surface)
                }
            } else {
                holder.progressBar.visibility = View.GONE
                Toast.makeText(this@OverlayStreamService, "Resize failed: $err", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startDecoding(holder: OverlayWindowHolder, s: Surface) {
        holder.decodeJob?.cancel()
        holder.decodeJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val socket = holder.session.videoSocket ?: return@launch
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
                var configuredW = holder.session.videoWidth
                var configuredH = holder.session.videoHeight
                holder.decodedWidth = configuredW
                holder.decodedHeight = configuredH
                holder.textureView.post { applyUnstretchedTransform(holder.textureView, configuredW, configuredH) }
                var mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val lowLatency = ScrcpyEngine.isLowLatencyMode()
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, configuredW, configuredH).apply {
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
                mc.configure(fmt, s, null, 0)
                mc.start()
                holder.codec = mc

                var frameBuf = ByteArray(256 * 1024)
                val info = MediaCodec.BufferInfo()
                val flagConfig = 1L shl 63
                val flagKeyFrame = 1L shl 62
                var framePtsUs = 0L

                while (holder.session.isActive && !holder.isClosed) {
                    val ptsAndFlags = dis.readLong()
                    val upper32 = (ptsAndFlags ushr 32).toInt()
                    if (upper32 == 0x80000000.toInt() || upper32 == 0x80000001.toInt()) {
                        // Streamer.writeSessionMeta(newW, newH, flex): 12-byte header (flags + width + height)
                        val newW = (ptsAndFlags and 0xFFFFFFFFL).toInt()
                        val newH = dis.readInt()
                        Log.d(TAG, "Received SessionMeta resize: ${newW}x${newH} (cur=${configuredW}x${configuredH})")
                        if (newW > 0 && newH > 0 && (newW != configuredW || newH != configuredH)) {
                            try { mc.stop(); mc.release() } catch (_: Exception) {}
                            val freshSurface = swapOverlaySurface(holder) ?: s
                            configuredW = newW
                            configuredH = newH
                            mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                            val newFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, configuredW, configuredH).apply {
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
                            mc.configure(newFmt, freshSurface, null, 0)
                            mc.start()
                            holder.codec = mc
                            holder.decodedWidth = configuredW
                            holder.decodedHeight = configuredH
                            holder.session.videoWidth = configuredW
                            holder.session.videoHeight = configuredH
                            holder.textureView.post { applyUnstretchedTransform(holder.textureView, configuredW, configuredH) }
                            Log.d(TAG, "Swapped Surface & MediaCodec -> ${configuredW}x${configuredH}")
                        }
                        continue
                    }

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

                    var queued = false
                    while (!queued && holder.session.isActive && !holder.isClosed) {
                        drainCodec(holder, mc, info)
                        val inIdx = mc.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf: ByteBuffer? = mc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(frameBuf, 0, packetSize)
                            mc.queueInputBuffer(inIdx, 0, packetSize, pts, codecFlags)
                            queued = true
                        }
                    }
                    drainCodec(holder, mc, info)
                }
            } catch (e: Exception) {
                if (!holder.isClosed) Log.e(TAG, "Overlay decode error", e)
            }
        }
    }

    private suspend fun swapOverlaySurface(holder: OverlayWindowHolder): Surface? {
        val deferred = kotlinx.coroutines.CompletableDeferred<Surface?>()
        withContext(Dispatchers.Main) {
            if (holder.isClosed) {
                deferred.complete(null)
                return@withContext
            }
            val oldTv = holder.textureView
            val newTv = TextureView(this@OverlayStreamService).apply {
                isOpaque = false
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            }
            newTv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    val ns = Surface(st)
                    holder.surface = ns
                    if (!deferred.isCompleted) deferred.complete(ns)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    val dw = if (holder.decodedWidth > 0) holder.decodedWidth else holder.session.videoWidth
                    val dh = if (holder.decodedHeight > 0) holder.decodedHeight else holder.session.videoHeight
                    if (dw > 0 && dh > 0) applyUnstretchedTransform(newTv, dw, dh)
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    try { holder.surface?.release() } catch (_: Exception) {}
                    holder.surface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            holder.touchListener?.let { newTv.setOnTouchListener(it) }

            val idx = holder.contentFrame.indexOfChild(oldTv).coerceAtLeast(0)
            holder.contentFrame.removeView(oldTv)
            holder.contentFrame.addView(newTv, idx)
            holder.textureView = newTv
        }
        return kotlinx.coroutines.withTimeoutOrNull(2000L) { deferred.await() }
    }

    private fun drainCodec(holder: OverlayWindowHolder, mc: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = mc.outputFormat
                val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                if (w > 0 && h > 0) {
                    holder.decodedWidth = w
                    holder.decodedHeight = h
                    holder.textureView.post { applyUnstretchedTransform(holder.textureView, w, h) }
                    Log.d(TAG, "Output format changed to ${w}x${h} (session=${holder.session.videoWidth}x${holder.session.videoHeight})")
                }
            } else if (outIdx >= 0) {
                mc.releaseOutputBuffer(outIdx, true)
            } else {
                break
            }
        }
    }

    private fun closeOverlay(holder: OverlayWindowHolder) {
        if (holder.isClosed) return
        holder.isClosed = true
        activeOverlays.remove(holder)
        holder.session.stop()
        try {
            holder.codec?.stop()
            holder.codec?.release()
        } catch (_: Exception) {}
        try {
            holder.surface?.release()
        } catch (_: Exception) {}
        try {
            windowManager.removeView(holder.rootView)
        } catch (_: Exception) {}

        if (activeOverlays.isEmpty() && appGridRoot == null) {
            stopSelf()
        }
    }

    private data class GridAppEntry(val pkg: String, val label: String)

    private fun toggleAppGridLauncher() {
        if (appGridRoot != null) {
            closeAppGridLauncher()
            return
        }

        val density = resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        val boxW = minOf(dp(340), (screenW * 0.85f).toInt())
        val boxH = minOf(dp(440), (screenH * 0.72f).toInt())

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            boxW,
            boxH,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenW - boxW) / 2).coerceAtLeast(0)
            y = ((screenH - boxH) / 2).coerceAtLeast(dp(32))
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE1E1E24"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(12))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) elevation = dp(12).toFloat()
        }

        // Draggable header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        val tvTitle = TextView(this).apply {
            text = "Launch Phone App"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = ImageView(this).apply {
            setImageResource(R.drawable.ic_remote_close)
            setColorFilter(Color.parseColor("#FF5252"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { closeAppGridLauncher() }
        }
        header.addView(tvTitle)
        header.addView(btnClose)
        root.addView(header)

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        header.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX + (ev.rawX - downX).toInt()).coerceIn(0, (screenW - params.width).coerceAtLeast(0))
                    params.y = (startY + (ev.rawY - downY).toInt()).coerceIn(0, (screenH - params.height).coerceAtLeast(0))
                    try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        // Search box
        val etSearch = EditText(this).apply {
            hint = "Search apps..."
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            setTextColor(Color.WHITE)
            textSize = 13f
            isSingleLine = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22FFFFFF"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        root.addView(etSearch)

        val progress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(16)
                bottomMargin = dp(8)
            }
        }
        root.addView(progress)

        val allEntries = mutableListOf<GridAppEntry>()
        val filteredEntries = mutableListOf<GridAppEntry>()

        val rv = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@OverlayStreamService, 4)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = filteredEntries.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val cell = LinearLayout(this@OverlayStreamService).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    background = android.util.TypedValue().let { tv ->
                        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                        androidx.core.content.ContextCompat.getDrawable(this@OverlayStreamService, tv.resourceId)
                    }
                }
                val iv = ImageView(this@OverlayStreamService).apply {
                    id = android.R.id.icon
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val tv = TextView(this@OverlayStreamService).apply {
                    id = android.R.id.text1
                    setTextColor(Color.parseColor("#EEFFFFFF"))
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4)
                    }
                }
                cell.addView(iv)
                cell.addView(tv)
                return object : RecyclerView.ViewHolder(cell) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = filteredEntries[position]
                val iv = holder.itemView.findViewById<ImageView>(android.R.id.icon)
                val tv = holder.itemView.findViewById<TextView>(android.R.id.text1)
                tv.text = item.label
                val bmp = AppMetaCache.getIcon(this@OverlayStreamService, item.pkg)
                if (bmp != null) {
                    iv.clearColorFilter()
                    iv.setImageBitmap(bmp)
                } else {
                    iv.setImageResource(R.drawable.ic_apps_grid)
                    iv.setColorFilter(Color.parseColor("#88FFFFFF"))
                }
                holder.itemView.setOnClickListener {
                    launchAppFromGrid(item)
                    closeAppGridLauncher()
                }
            }
        }
        rv.adapter = adapter
        root.addView(rv)

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim() ?: ""
                filteredEntries.clear()
                if (q.isEmpty()) filteredEntries.addAll(allEntries)
                else filteredEntries.addAll(allEntries.filter {
                    it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true)
                })
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        appGridRoot = root
        try {
            windowManager.addView(root, params)
        } catch (e: Exception) {
            appGridRoot = null
            Toast.makeText(this, "Overlay error: ${e.message}", Toast.LENGTH_SHORT).show()
            return
        }

        serviceScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                var out = AdbEngine.shell("pm list packages -3")
                if (out.isBlank() || out.startsWith("Error:")) {
                    out = AdbEngine.shell("pm list packages")
                }
                val labels = AppMetaCache.fetchLabels()
                val list = mutableListOf<GridAppEntry>()
                out.lines().forEach { line ->
                    val pkg = line.removePrefix("package:").trim().substringAfterLast('=')
                    if (pkg.isNotEmpty() && !pkg.startsWith("Error:")) {
                        list.add(GridAppEntry(pkg, labels[pkg] ?: pkg))
                    }
                }
                list.sortBy { it.label.lowercase() }
                list
            }
            if (appGridRoot == null) return@launch
            progress.visibility = View.GONE
            allEntries.clear()
            allEntries.addAll(parsed)
            val q = etSearch.text?.toString()?.trim() ?: ""
            filteredEntries.clear()
            if (q.isEmpty()) filteredEntries.addAll(allEntries)
            else filteredEntries.addAll(allEntries.filter {
                it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true)
            })
            adapter.notifyDataSetChanged()

            AppMetaCache.fetchIconsForPackages(applicationContext, parsed.map { it.pkg }) {
                withContext(Dispatchers.Main) {
                    if (appGridRoot != null) adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun launchAppFromGrid(item: GridAppEntry) {
        val saved = AppLaunchPrefs.get(this, AdbEngine.currentTarget, item.pkg)
        val presets = PresetManager.getAllPresets(this)
        val preset = presets.firstOrNull { it.name == saved.presetName } ?: presets.firstOrNull()
        val wmSize = preset?.targetWmSize?.takeIf { it != "Original" && it.contains("x") && preset.name != "Default" } ?: "540x960"
        val wmDpi = preset?.targetWmDpi?.takeIf { it != "Original" && preset.name != "Default" } ?: "200"
        val newDisplaySpec = "$wmSize/$wmDpi"
        val resStr = preset?.streamResolution ?: "720p"
        val bitStr = preset?.bitrate ?: "8Mbps"
        val maxSize = when (resStr) {
            "1080p" -> 1080
            "Original" -> 0
            else -> 720
        }
        val bitRate = when (bitStr) {
            "4Mbps" -> 4_000_000
            "12Mbps" -> 12_000_000
            "16Mbps" -> 16_000_000
            else -> 8_000_000
        }
        addOverlayWindow(item.pkg, item.label, newDisplaySpec, true, maxSize, bitRate)
    }

    private fun closeAppGridLauncher() {
        val root = appGridRoot ?: return
        appGridRoot = null
        try { windowManager.removeView(root) } catch (_: Exception) {}
        if (activeOverlays.isEmpty()) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        closeAppGridLauncher()
        activeOverlays.toList().forEach { closeOverlay(it) }
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
