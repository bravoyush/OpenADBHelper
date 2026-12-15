package com.github.adbhelper.engine

import android.content.Context
import org.json.JSONObject

enum class LaunchMode(val id: String, val label: String) {
    FREEFORM("freeform", "OS Freeform Window"),
    SYSTEM_OVERLAY("system_overlay", "System Overlay (Samsung Floating)"),
    OVERLAY("overlay", "Mini Desktop (Multi-Stream)"),
    FULLSCREEN("fullscreen", "Fullscreen Virtual Display"),
    PHONE("phone", "Phone Screen (No Stream)");

    companion object {
        fun fromId(id: String?): LaunchMode =
            values().firstOrNull { it.id == id } ?: FREEFORM
    }
}

data class AppLaunchConfig(
    val launchMode: LaunchMode = LaunchMode.FREEFORM,
    val presetName: String = "Default",
    val flexMode: Boolean = false
)

/**
 * Stores per-device, per-app launch preferences (LaunchMode, Preset, Flex Mode).
 */
object AppLaunchPrefs {
    private const val PREFS_NAME = "app_launch_prefs"
    const val SCOPE_APPS = "apps"
    const val SCOPE_DRAWER = "drawer"

    private fun normalizeDeviceKey(deviceTarget: String): String {
        val trimmed = deviceTarget.trim()
        if (trimmed.isEmpty()) return "default_device"
        // If wireless IP:port, key by IP so port changes don't lose saved per-device settings
        val hostPart = trimmed.substringBefore(":")
        return if (hostPart.count { it == '.' } == 3) hostPart else trimmed
    }

    private fun keyFor(deviceTarget: String, packageName: String, scope: String = SCOPE_APPS): String {
        val dev = normalizeDeviceKey(deviceTarget)
        return if (scope == SCOPE_APPS) "$dev::$packageName" else "$dev::$scope::$packageName"
    }

    private fun defaultKeyFor(deviceTarget: String, scope: String = SCOPE_APPS): String {
        val dev = normalizeDeviceKey(deviceTarget)
        return if (scope == SCOPE_APPS) "$dev::__DEFAULT_PROFILE__" else "$dev::$scope::__DEFAULT_PROFILE__"
    }

    fun getDefaultProfile(context: Context, deviceTarget: String, scope: String = SCOPE_APPS): AppLaunchConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(defaultKeyFor(deviceTarget, scope), null)
            ?: return if (scope == SCOPE_DRAWER) {
                AppLaunchConfig(launchMode = LaunchMode.SYSTEM_OVERLAY, flexMode = true)
            } else {
                AppLaunchConfig(launchMode = LaunchMode.SYSTEM_OVERLAY, flexMode = false)
            }
        return parseConfig(raw)
    }

    fun saveDefaultProfile(context: Context, deviceTarget: String, config: AppLaunchConfig, scope: String = SCOPE_APPS) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(defaultKeyFor(deviceTarget, scope), encodeConfig(config)).apply()
    }

    fun getEffective(
        context: Context,
        deviceTarget: String,
        packageName: String,
        scope: String = SCOPE_APPS
    ): AppLaunchConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(keyFor(deviceTarget, packageName, scope), null)
            ?: return getDefaultProfile(context, deviceTarget, scope)
        return parseConfig(raw)
    }

    fun get(context: Context, deviceTarget: String, packageName: String, scope: String = SCOPE_APPS): AppLaunchConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(keyFor(deviceTarget, packageName, scope), null) ?: return AppLaunchConfig()
        return parseConfig(raw)
    }

    fun save(
        context: Context,
        deviceTarget: String,
        packageName: String,
        config: AppLaunchConfig,
        scope: String = SCOPE_APPS
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(keyFor(deviceTarget, packageName, scope), encodeConfig(config)).apply()
    }

    fun clear(context: Context, deviceTarget: String, packageName: String, scope: String = SCOPE_APPS) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(keyFor(deviceTarget, packageName, scope)).apply()
    }

    private fun parseConfig(raw: String): AppLaunchConfig {
        return try {
            val obj = JSONObject(raw)
            AppLaunchConfig(
                launchMode = LaunchMode.fromId(obj.optString("launchMode")),
                presetName = obj.optString("presetName", "Default").ifEmpty { "Default" },
                flexMode = obj.optBoolean("flexMode", false)
            )
        } catch (_: Exception) {
            AppLaunchConfig()
        }
    }

    private fun encodeConfig(config: AppLaunchConfig): String {
        return JSONObject().apply {
            put("launchMode", config.launchMode.id)
            put("presetName", config.presetName)
            put("flexMode", config.flexMode)
        }.toString()
    }
}
