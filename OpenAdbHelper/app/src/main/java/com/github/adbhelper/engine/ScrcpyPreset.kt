package com.github.adbhelper.engine

import android.content.Context
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ScrcpyPreset(
    val id: String,
    val name: String,
    val isPermanent: Boolean = false,
    val streamResolution: String = "Auto Adjust",
    val targetWmSize: String = "Original",
    val targetWmDpi: String = "Original",
    val bitrate: String = "12Mbps",
    val aspectRatio: String = "Keep Original",
    val navbarPos: String = "Floating",
    val fullscreen: Boolean = true,
    val screenOff: Boolean = true,
    val compatMode: Boolean = false
)

object PresetManager {
    private const val PREFS_NAME = "scrcpy_presets_prefs"
    private const val KEY_CUSTOM_PRESETS = "custom_presets_json"
    private const val KEY_SELECTED_ID = "selected_preset_id"

    const val ID_DEFAULT = "default"
    const val ID_TABLET = "tablet"

    fun getTabletMetrics(context: Context): Pair<String, String> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val sizeStr = "${dm.widthPixels}x${dm.heightPixels}"
        val dpiStr = dm.densityDpi.toString()
        return Pair(sizeStr, dpiStr)
    }

    fun getPermanentPresets(context: Context): List<ScrcpyPreset> {
        val (tabSize, tabDpi) = getTabletMetrics(context)
        return listOf(
            ScrcpyPreset(
                id = ID_DEFAULT,
                name = "Default",
                isPermanent = true,
                streamResolution = "Auto Adjust",
                targetWmSize = "Original",
                targetWmDpi = "Original",
                bitrate = "12Mbps",
                aspectRatio = "Keep Original",
                navbarPos = "Floating",
                fullscreen = true,
                screenOff = true,
                compatMode = false
            ),
            ScrcpyPreset(
                id = ID_TABLET,
                name = "This Device Res ($tabSize, ${tabDpi}dpi)",
                isPermanent = true,
                streamResolution = "Auto Adjust",
                targetWmSize = "Match Tablet",
                targetWmDpi = "Match Tablet",
                bitrate = "12Mbps",
                aspectRatio = "Keep Original",
                navbarPos = "Floating",
                fullscreen = true,
                screenOff = true,
                compatMode = false
            )
        )
    }

    fun getAllPresets(context: Context): List<ScrcpyPreset> {
        val list = mutableListOf<ScrcpyPreset>()
        list.addAll(getPermanentPresets(context))
        list.addAll(getCustomPresets(context))
        return list
    }

    fun getCustomPresets(context: Context): List<ScrcpyPreset> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM_PRESETS, "[]") ?: "[]"
        val result = mutableListOf<ScrcpyPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    ScrcpyPreset(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        name = obj.optString("name", "Custom"),
                        isPermanent = false,
                        streamResolution = obj.optString("streamResolution", "Auto Adjust"),
                        targetWmSize = obj.optString("targetWmSize", "Original"),
                        targetWmDpi = obj.optString("targetWmDpi", "Original"),
                        bitrate = obj.optString("bitrate", "12Mbps"),
                        aspectRatio = obj.optString("aspectRatio", "Keep Original"),
                        navbarPos = obj.optString("navbarPos", "Floating"),
                        fullscreen = obj.optBoolean("fullscreen", true),
                        screenOff = obj.optBoolean("screenOff", true),
                        compatMode = obj.optBoolean("compatMode", false)
                    )
                )
            }
        } catch (_: Exception) {}
        return result
    }

    private fun saveCustomPresetsList(context: Context, list: List<ScrcpyPreset>) {
        val arr = JSONArray()
        for (p in list) {
            if (p.isPermanent) continue
            val obj = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("streamResolution", p.streamResolution)
                put("targetWmSize", p.targetWmSize)
                put("targetWmDpi", p.targetWmDpi)
                put("bitrate", p.bitrate)
                put("aspectRatio", p.aspectRatio)
                put("navbarPos", p.navbarPos)
                put("fullscreen", p.fullscreen)
                put("screenOff", p.screenOff)
                put("compatMode", p.compatMode)
            }
            arr.put(obj)
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_PRESETS, arr.toString())
            .apply()
    }

    fun addOrUpdatePreset(context: Context, preset: ScrcpyPreset): ScrcpyPreset {
        val existing = getCustomPresets(context).toMutableList()
        val idx = existing.indexOfFirst { it.id == preset.id }
        val finalPreset = if (preset.isPermanent) {
            preset.copy(id = UUID.randomUUID().toString(), isPermanent = false)
        } else {
            preset
        }
        if (idx >= 0) {
            existing[idx] = finalPreset
        } else {
            existing.add(finalPreset)
        }
        saveCustomPresetsList(context, existing)
        setSelectedPresetId(context, finalPreset.id)
        return finalPreset
    }

    fun deletePreset(context: Context, id: String) {
        val existing = getCustomPresets(context).filter { it.id != id }
        saveCustomPresetsList(context, existing)
        if (getSelectedPresetId(context) == id) {
            setSelectedPresetId(context, ID_DEFAULT)
        }
    }

    fun getSelectedPresetId(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SELECTED_ID, ID_DEFAULT) ?: ID_DEFAULT
    }

    fun setSelectedPresetId(context: Context, id: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_ID, id)
            .apply()
    }
}
