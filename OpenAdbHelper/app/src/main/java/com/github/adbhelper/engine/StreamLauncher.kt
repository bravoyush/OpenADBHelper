package com.github.adbhelper.engine

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.github.adbhelper.ui.FreeformStreamActivity
import com.github.adbhelper.ui.MultiWindowActivity
import com.github.adbhelper.ui.RemoteActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Shared launcher & external broadcast contract for starting/stopping per-app streams
 * from AppsFragment, AppDrawerActivity, external apps, launchers, and rooted/ADB scripts.
 */
object StreamLauncher {

    const val ACTION_LAUNCH_APP_STREAM = "com.github.adbhelper.action.LAUNCH_APP_STREAM"
    const val ACTION_STOP_STREAM = "com.github.adbhelper.action.STOP_STREAM"
    const val ACTION_OPEN_APP_DRAWER = "com.github.adbhelper.action.OPEN_APP_DRAWER"
    const val ACTION_CONNECT_DEVICE = "com.github.adbhelper.action.CONNECT_DEVICE"

    const val EVENT_STREAM_STARTED = "com.github.adbhelper.event.STREAM_STARTED"
    const val EVENT_STREAM_STOPPED = "com.github.adbhelper.event.STREAM_STOPPED"
    const val EVENT_DEVICE_CHANGED = "com.github.adbhelper.event.DEVICE_CHANGED"
    const val EVENT_APPS_UPDATED = "com.github.adbhelper.event.APPS_UPDATED"

    const val EXTRA_PACKAGE = "package"
    const val EXTRA_TARGET = "target"
    const val EXTRA_MODE = "mode"
    const val EXTRA_PRESET = "preset"
    const val EXTRA_FLEX = "flex"
    const val EXTRA_LABEL = "label"
    const val EXTRA_NEW_DISPLAY = "new_display"
    const val EXTRA_RESOLUTION = "resolution"
    const val EXTRA_BITRATE = "bitrate"

    fun launchApp(
        context: Context,
        packageName: String,
        appLabel: String? = null,
        configOverride: AppLaunchConfig? = null,
        targetOverride: String? = null,
        newDisplayOverride: String? = null,
        resolutionOverride: Int = 0,
        bitrateOverride: Int = 0,
        allowOverlayPermissionPrompt: Boolean = true,
        scope: String = AppLaunchPrefs.SCOPE_APPS
    ): Boolean {
        val cleanPkg = packageName.trim()
        val target = targetOverride?.trim()?.ifEmpty { null } ?: AdbEngine.currentTarget
        if (target.isEmpty()) {
            Toast.makeText(context, "No ADB device connected", Toast.LENGTH_SHORT).show()
            return false
        }
        if (AdbEngine.currentTarget != target) {
            AdbEngine.currentTarget = target
        }

        val cfg = configOverride ?: if (cleanPkg.isNotEmpty()) {
            AppLaunchPrefs.getEffective(context, target, cleanPkg, scope)
        } else {
            AppLaunchPrefs.getDefaultProfile(context, target, scope)
        }
        val label = appLabel?.ifBlank { null } ?: if (cleanPkg.isNotEmpty()) AppMetaCache.getLabel(cleanPkg) else "Phone Screen"

        if (cfg.launchMode == LaunchMode.PHONE) {
            if (cleanPkg.isEmpty()) return false
            CoroutineScope(Dispatchers.IO).launch {
                AdbEngine.shell("monkey -p $cleanPkg -c android.intent.category.LAUNCHER 1")
            }
            broadcastEvent(context, EVENT_STREAM_STARTED, mapOf(
                EXTRA_TARGET to target,
                EXTRA_PACKAGE to cleanPkg,
                EXTRA_MODE to cfg.launchMode.id,
                EXTRA_LABEL to label
            ))
            return true
        }

        val presets = PresetManager.getAllPresets(context)
        val preset = presets.firstOrNull { it.name == cfg.presetName } ?: presets.first()
        val (tabSize, tabDpi) = PresetManager.getTabletMetrics(context)
        val resolvedSize = if (preset.targetWmSize == "Match Tablet") tabSize else preset.targetWmSize
        val resolvedDpi = if (preset.targetWmDpi == "Match Tablet") tabDpi else preset.targetWmDpi

        val newDisplaySpec = newDisplayOverride?.trim()?.ifEmpty { null } ?: when {
            resolvedSize != "Original" && resolvedDpi != "Original" -> "$resolvedSize/$resolvedDpi"
            resolvedSize != "Original" -> resolvedSize
            resolvedDpi != "Original" -> "/$resolvedDpi"
            cfg.launchMode == LaunchMode.FULLSCREEN -> "auto"
            else -> ""
        }

        val resolution = if (resolutionOverride > 0) resolutionOverride else preset.streamResolution
        val bitrate = if (bitrateOverride > 0) bitrateOverride else preset.bitrate

        if (cfg.launchMode == LaunchMode.SYSTEM_OVERLAY) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                if (allowOverlayPermissionPrompt) {
                    Toast.makeText(
                        context,
                        "Grant 'Display over other apps' permission and tap Launch again",
                        Toast.LENGTH_LONG
                    ).show()
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    ).apply {
                        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(permIntent)
                }
                return false
            }
            val svcIntent = Intent(context, OverlayStreamService::class.java).apply {
                putExtra("TARGET", target)
                putExtra("EXTRA_NEW_DISPLAY", newDisplaySpec)
                putExtra("EXTRA_START_APP", cleanPkg)
                putExtra("EXTRA_APP_LABEL", label)
                putExtra("EXTRA_FREE_RESIZE", cfg.flexMode)
                putExtra("EXTRA_RESOLUTION", resolution)
                putExtra("EXTRA_BITRATE", bitrate)
            }
            ContextCompat.startForegroundService(context, svcIntent)
            broadcastEvent(context, EVENT_STREAM_STARTED, mapOf(
                EXTRA_TARGET to target,
                EXTRA_PACKAGE to cleanPkg,
                EXTRA_MODE to cfg.launchMode.id,
                EXTRA_LABEL to label
            ))
            return true
        }

        val targetCls = when (cfg.launchMode) {
            LaunchMode.FREEFORM -> FreeformStreamActivity::class.java
            LaunchMode.OVERLAY -> MultiWindowActivity::class.java
            else -> RemoteActivity::class.java
        }

        val intent = Intent(context, targetCls).apply {
            putExtra("TARGET", target)
            putExtra("EXTRA_NEW_DISPLAY", newDisplaySpec)
            putExtra("EXTRA_START_APP", cleanPkg)
            putExtra("EXTRA_APP_LABEL", label)
            putExtra("EXTRA_FREE_RESIZE", cfg.flexMode)
            putExtra("EXTRA_RESOLUTION", resolution)
            putExtra("EXTRA_BITRATE", bitrate)
            putExtra("EXTRA_ASPECT", preset.aspectRatio)
            putExtra("EXTRA_NAVBAR", preset.navbarPos)
            putExtra("EXTRA_FULLSCREEN", preset.fullscreen)
            putExtra("EXTRA_SCREEN_OFF", false)
            putExtra("EXTRA_COMPAT_MODE", false)
            putExtra(
                "EXTRA_ORIENTATION",
                context.getSharedPreferences("adb_helper_prefs", Context.MODE_PRIVATE)
                    .getString("remote_orientation", "Auto Rotate")
            )
            if (cfg.launchMode == LaunchMode.FREEFORM) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        if (cfg.launchMode == LaunchMode.FREEFORM && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val dm = context.resources.displayMetrics
            val maxW = dm.widthPixels * 0.80f
            val maxH = dm.heightPixels * 0.80f
            var winW = maxW.toInt()
            var winH = maxH.toInt()
            val dimMatch = Regex("(\\d+)x(\\d+)").find(newDisplaySpec)
            if (dimMatch != null) {
                val tw = dimMatch.groupValues[1].toFloatOrNull() ?: 1080f
                val th = dimMatch.groupValues[2].toFloatOrNull() ?: 1920f
                val scale = minOf(maxW / tw, maxH / th)
                winW = (tw * scale).toInt().coerceAtLeast(360)
                winH = (th * scale).toInt().coerceAtLeast(480)
            } else {
                winW = (maxH * 0.5625f).toInt().coerceAtMost(maxW.toInt()).coerceAtLeast(360)
                winH = maxH.toInt().coerceAtLeast(480)
            }
            val left = ((dm.widthPixels - winW) / 2).coerceAtLeast(0)
            val top = ((dm.heightPixels - winH) / 2).coerceAtLeast(0)
            val bounds = android.graphics.Rect(left, top, left + winW, top + winH)
            val options = android.app.ActivityOptions.makeBasic().setLaunchBounds(bounds)
            context.startActivity(intent, options.toBundle())
        } else {
            context.startActivity(intent)
        }

        broadcastEvent(context, EVENT_STREAM_STARTED, mapOf(
            EXTRA_TARGET to target,
            EXTRA_PACKAGE to cleanPkg,
            EXTRA_MODE to cfg.launchMode.id,
            EXTRA_LABEL to label
        ))
        return true
    }

    fun stopStreams(context: Context, reason: String = "requested") {
        try {
            context.stopService(Intent(context, OverlayStreamService::class.java))
        } catch (_: Exception) {}
        broadcastEvent(context, EVENT_STREAM_STOPPED, mapOf("reason" to reason))
    }

    fun broadcastEvent(context: Context, action: String, extras: Map<String, String> = emptyMap()) {
        try {
            val intent = Intent(action).apply {
                extras.forEach { (k, v) -> putExtra(k, v) }
            }
            context.sendBroadcast(intent)
        } catch (_: Exception) {}
    }
}
