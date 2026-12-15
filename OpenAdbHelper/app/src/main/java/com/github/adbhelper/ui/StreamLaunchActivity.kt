package com.github.adbhelper.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.AppLaunchPrefs
import com.github.adbhelper.engine.LaunchMode
import com.github.adbhelper.engine.StreamLauncher
import kotlinx.coroutines.launch

/**
 * Exported trampoline Activity so external apps, launchers, and `adb shell am start`
 * can launch per-app streams via Intent action or `adbhelper://stream?...` URI
 * without hitting Android background-activity-launch restrictions.
 */
class StreamLaunchActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uri = intent.data
        val pkg = intent.getStringExtra(StreamLauncher.EXTRA_PACKAGE)
            ?: intent.getStringExtra("EXTRA_START_APP")
            ?: uri?.getQueryParameter("package")
            ?: ""
        val target = intent.getStringExtra(StreamLauncher.EXTRA_TARGET)
            ?: intent.getStringExtra("TARGET")
            ?: uri?.getQueryParameter("target")
        val modeStr = intent.getStringExtra(StreamLauncher.EXTRA_MODE)
            ?: uri?.getQueryParameter("mode")
        val presetName = intent.getStringExtra(StreamLauncher.EXTRA_PRESET)
            ?: uri?.getQueryParameter("preset")
        val flexStr = uri?.getQueryParameter("flex")
        val hasFlex = intent.hasExtra(StreamLauncher.EXTRA_FLEX) || flexStr != null
        val flex = if (intent.hasExtra(StreamLauncher.EXTRA_FLEX)) {
            intent.getBooleanExtra(StreamLauncher.EXTRA_FLEX, false)
        } else {
            flexStr.equals("true", ignoreCase = true) || flexStr == "1"
        }
        val newDisplay = intent.getStringExtra(StreamLauncher.EXTRA_NEW_DISPLAY)
            ?: uri?.getQueryParameter("new_display")
        val res = intent.getIntExtra(
            StreamLauncher.EXTRA_RESOLUTION,
            uri?.getQueryParameter("resolution")?.toIntOrNull() ?: 0
        )
        val bitrate = intent.getIntExtra(
            StreamLauncher.EXTRA_BITRATE,
            uri?.getQueryParameter("bitrate")?.toIntOrNull() ?: 0
        )
        val label = intent.getStringExtra(StreamLauncher.EXTRA_LABEL)
            ?: uri?.getQueryParameter("label")

        lifecycleScope.launch {
            if (!target.isNullOrBlank() && target != "usb") {
                if (AdbEngine.currentTarget != target) {
                    AdbEngine.connect(target)
                }
            } else if (AdbEngine.currentTarget.isEmpty()) {
                val first = AdbEngine.getDeviceList().firstOrNull()
                if (first != null) AdbEngine.currentTarget = first
            }

            val cfgOverride = if (modeStr != null || presetName != null || hasFlex) {
                val effectiveTarget = target?.ifBlank { null } ?: AdbEngine.currentTarget
                val base = if (pkg.isNotBlank()) {
                    AppLaunchPrefs.getEffective(this@StreamLaunchActivity, effectiveTarget, pkg)
                } else {
                    AppLaunchPrefs.getDefaultProfile(this@StreamLaunchActivity, effectiveTarget)
                }
                base.copy(
                    launchMode = if (modeStr != null) LaunchMode.fromId(modeStr) else base.launchMode,
                    presetName = presetName?.ifBlank { null } ?: base.presetName,
                    flexMode = if (hasFlex) flex else base.flexMode
                )
            } else null

            StreamLauncher.launchApp(
                context = this@StreamLaunchActivity,
                packageName = pkg,
                appLabel = label,
                configOverride = cfgOverride,
                targetOverride = target,
                newDisplayOverride = newDisplay,
                resolutionOverride = res,
                bitrateOverride = bitrate
            )
            finish()
        }
    }
}
