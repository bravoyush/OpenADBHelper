package com.github.adbhelper.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.github.adbhelper.ui.AppDrawerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Exported BroadcastReceiver allowing external apps, launchers, automation tools,
 * and rooted/ADB scripts (`am broadcast`) to launch/stop per-app streams or switch devices.
 */
class StreamControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext

        when (action) {
            StreamLauncher.ACTION_LAUNCH_APP_STREAM -> {
                val pkg = intent.getStringExtra(StreamLauncher.EXTRA_PACKAGE)
                    ?: intent.getStringExtra("EXTRA_START_APP")
                    ?: ""
                val target = intent.getStringExtra(StreamLauncher.EXTRA_TARGET)
                    ?: intent.getStringExtra("TARGET")
                val modeStr = intent.getStringExtra(StreamLauncher.EXTRA_MODE)
                val presetName = intent.getStringExtra(StreamLauncher.EXTRA_PRESET)
                val hasFlex = intent.hasExtra(StreamLauncher.EXTRA_FLEX)
                val flex = intent.getBooleanExtra(StreamLauncher.EXTRA_FLEX, false)
                val newDisplay = intent.getStringExtra(StreamLauncher.EXTRA_NEW_DISPLAY)
                val res = intent.getIntExtra(StreamLauncher.EXTRA_RESOLUTION, 0)
                val bitrate = intent.getIntExtra(StreamLauncher.EXTRA_BITRATE, 0)
                val label = intent.getStringExtra(StreamLauncher.EXTRA_LABEL)

                val cfgOverride = if (modeStr != null || presetName != null || hasFlex) {
                    val effectiveTarget = target?.ifBlank { null } ?: AdbEngine.currentTarget
                    val base = if (pkg.isNotBlank()) {
                        AppLaunchPrefs.getEffective(appCtx, effectiveTarget, pkg)
                    } else {
                        AppLaunchPrefs.getDefaultProfile(appCtx, effectiveTarget)
                    }
                    base.copy(
                        launchMode = if (modeStr != null) LaunchMode.fromId(modeStr) else base.launchMode,
                        presetName = presetName?.ifBlank { null } ?: base.presetName,
                        flexMode = if (hasFlex) flex else base.flexMode
                    )
                } else null

                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        if (!target.isNullOrBlank() && target != "usb") {
                            if (AdbEngine.currentTarget != target) {
                                AdbEngine.connect(target)
                            }
                        } else if (AdbEngine.currentTarget.isEmpty()) {
                            val first = AdbEngine.getDeviceList().firstOrNull()
                            if (first != null) AdbEngine.currentTarget = first
                        }
                        withContext(Dispatchers.Main) {
                            StreamLauncher.launchApp(
                                context = appCtx,
                                packageName = pkg,
                                appLabel = label,
                                configOverride = cfgOverride,
                                targetOverride = target,
                                newDisplayOverride = newDisplay,
                                resolutionOverride = res,
                                bitrateOverride = bitrate,
                                allowOverlayPermissionPrompt = false
                            )
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }

            StreamLauncher.ACTION_STOP_STREAM -> {
                StreamLauncher.stopStreams(appCtx, reason = "broadcast")
            }

            StreamLauncher.ACTION_OPEN_APP_DRAWER -> {
                val target = intent.getStringExtra(StreamLauncher.EXTRA_TARGET)
                    ?: intent.getStringExtra("TARGET")
                val drawerIntent = Intent(appCtx, AppDrawerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    if (!target.isNullOrBlank()) putExtra("TARGET", target)
                }
                appCtx.startActivity(drawerIntent)
            }

            StreamLauncher.ACTION_CONNECT_DEVICE -> {
                val target = intent.getStringExtra(StreamLauncher.EXTRA_TARGET)
                    ?: intent.getStringExtra("TARGET")
                    ?: return
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val (ok, _) = if (target == "usb") AdbEngine.connectUsb() else AdbEngine.connect(target)
                        if (ok) {
                            StreamLauncher.broadcastEvent(
                                appCtx,
                                StreamLauncher.EVENT_DEVICE_CHANGED,
                                mapOf(StreamLauncher.EXTRA_TARGET to AdbEngine.currentTarget)
                            )
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
