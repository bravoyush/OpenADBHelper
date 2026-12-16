package com.github.adbhelper

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.github.adbhelper.engine.AdbEngine
import com.github.adbhelper.engine.LanguageManager
import com.github.adbhelper.engine.ThemeManager
import java.io.File
import java.io.FileOutputStream

class AdbHelperApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        LanguageManager.applySavedLanguage(this)
        ThemeManager.applySavedNightMode(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                ThemeManager.applyToActivity(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
                    ThemeManager.applyToActivity(activity)
                }
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        initBinaries()
    }

    private fun initBinaries() {
        Thread {
            extractAsset("adb", executable = true)
            extractAsset("fastboot", executable = true)
            extractAsset("scrcpy_server_v1.jar", executable = false)
            extractAsset("scrcpy_server_v5.jar", executable = false)
            extractAsset("app_helper.jar", executable = false)
        }.start()
    }

    fun ensureAssetExtracted(assetName: String, executable: Boolean = false): File {
        val destFile = File(filesDir, assetName)
        if (!destFile.exists() || destFile.length() == 0L) {
            extractAsset(assetName, executable)
        }
        return destFile
    }

    private fun extractAsset(assetName: String, executable: Boolean): File {
        val destFile = File(filesDir, assetName)
        try {
            assets.open(assetName).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        if (executable) {
            destFile.setExecutable(true, false)
            destFile.setReadable(true, false)
            try {
                Runtime.getRuntime().exec(arrayOf("chmod", "755", destFile.absolutePath)).waitFor()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return destFile
    }

    companion object {
        lateinit var instance: AdbHelperApplication
            private set
    }
}
